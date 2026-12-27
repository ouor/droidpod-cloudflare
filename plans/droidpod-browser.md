# DroidPod Browser

> **Historical.** Shipped in v1.0.0; see [docs/](../docs/) for current behavior.

**Product brief · 2026-12-23 · Planned for [DroidPod 1.0](droidpod-1.0.md)**

**Release decision.** The first release requires [Remote Take Control](take-control.md), a shared DroidPod feature. This brief specifies its behavior for a managed browser profile. A user away from home must be able to finish a manual step in the agent's existing tab from their personal phone. If that requires walking back to the Android device during a normal paired session, the feature is not ready to ship.

The browser lab demonstrates parts of the engine. The existing [Take Control viewer](../docs/setup.md#take-control) operates the physical phone. Browser integration still needs a separate source of frames and input, a persistent profile and a browser namespace in the shared script runtime.

## The experience to ship

An owner has left a spare Android phone plugged in at home. They use Pickle on an iPhone and ask it to check the delivery status of their latest order. Pickle reaches a sign-in page.

1. **Pickle stops.** It tells the owner “Sign in to continue” and offers one **Open DroidPod Browser** link. It never asks for a password, code or screenshot in chat.
2. **The owner opens the link in Safari.** After verifying the owner session, DroidPod identifies the requesting client and the actual site origin. It explains what Pickle can see after control returns. Opening a link or generating a chat preview grants no access.
3. **The owner taps Take Control.** They see the existing Chromium tab, including its current form and scroll position. They can zoom, scroll, tap and type with their own keyboard. The Android display stays off. Pickle cannot see the stream, typed text or page state.
4. **The owner finishes the manual step.** The toolbar shows the current site origin, who has control, connection status, **Return to Pickle** and **End task**. A site cannot draw over this toolbar. If the origin changes, the toolbar changes with it.
5. **The owner chooses what happens next.** Returning lets the named client read and operate the signed-in page. **End task** closes every tab and invalidates the task ID. Any paired client can start a new task using the saved sign-ins. Closing Safari or losing connectivity leaves the agent blocked.
6. **Pickle resumes from fresh state.** It reads a new snapshot of the same tab and reports the delivery status. If the client cannot wait in the background, the owner can say “Continue” in chat. That message alone cannot return control.

The successful path needs one DroidPod APK, an ordinary browser on the owner's device and the existing DroidPod HTTPS endpoint. No companion installation, PC, ADB, new account or additional relay service is required.

## What ships

| Area | First-release requirement |
| --- | --- |
| Browser | One DroidPod-managed Chromium browser. Desktop at 1440 × 900 and mobile at 390 × 844. Choose the preset before navigation. Zooming the viewer preserves the tab's layout. |
| Session | One active client and one browser task at a time, up to 10,000 tabs including popups, with four live renderers. Bind each live task to its client. All paired clients share signed-in sites across tasks. **Clear site data** on the phone ends the task and wipes the profile. |
| Automation | Navigate, go back, reload, inspect a compact snapshot, target by reference, role and name or CSS selector, click, type, scroll, wait for a condition, switch tabs and capture a browser frame. Reject ambiguous or stale targets. For everything else `page.evaluate()` runs JavaScript in the page and `page.cdp()` calls one DevTools method on it, as in ego-browser. See [what they give up](#page-scripts-and-devtools-methods). |
| Owner control | Remote live view of one tab, touch and text input including Korean composition, zoom, popup switching within the task, reconnect, explicit return and end. The owner can initiate a takeover from their authenticated owner page even if Pickle did not request help. |
| Android app | Enable or disable the feature, show active control and allow the owner to stop it. Preserve Pause and Revoke All. Start the engine on demand. Existing Android browsers retain ordinary accessibility support. |
| Runtime | Keep browser work independent of the physical screen lease. A browser action must never tap the foreground Android app, wake the phone or dismiss the keyguard. Report interruptions honestly. |

**Outside this release.** A full Android browser UI, multiple simultaneous agents, a profile chooser, bookmarks, history UI, extensions, uploads, downloads and arbitrary viewport sizes. Device-bound biometric, passkey, app-switch and payment prompts may require local action. Explain that limitation and offer **End task**.

## The script experience

Follow ego-browser's rhythm of observing a page, acting on known targets, waiting for a specific change and returning the smallest useful result. Use DroidPod's [checked TypeScript contract](droidpod-1.0.md#type-checking-before-execution) and synchronous host calls. This is an interaction model, with no dependency on a desktop browser, Node or a second automation protocol.

### Task, page and element lifetimes

| Object | Retained across calls | Invalidated by |
| --- | --- | --- |
| Browser task | The server returns an opaque `task_id` bound to the client and live task. A continuation supplies it explicitly. | Release, task termination or loss of the runtime. Never silently create a substitute. |
| Page | A task-local label such as `p1` continues to identify the same tab after navigation. Reacquire its handle with `browser.page("p1")` in each run. | Closing the tab or losing the task. Never reuse a closed label in that task. |
| Element | A short reference such as `@21` can be used in a later run on the same live snapshot. A role and name or CSS selector resolves again at use time. | A newer snapshot, relevant page change, navigation, resize or change of control. Never retarget an old reference to a different element. |
| Script variables | Only bounded data explicitly returned to the caller survives. A new VM receives the next call's arguments. | End of the run. Live page handles, host functions and site credentials cannot be serialized. |

Omitting `task_id` starts a task only when the first browser operation opens a page and the browser is available. Return `busy` if another task already holds it. Verify ownership on every call. References are scoped to a particular task, page, document and observation. Allocate them uniquely within a task so a reference copied to the wrong page fails. A task ID, label or reference never grants access.

### One round of work

- Start with `browser.open(url, {mode: "desktop"})`. Reuse a known page with `page.goto(url)`. Use `page.snapshot()` for a compact view of visible elements, their roles, names and references. Mark truncation explicitly. Use `page.readField()` if one value is enough. Only request a screenshot when the snapshot cannot answer the question.
- Use the observed reference for the next action and a stable selector for repeated work. Require a unique match for single-element actions. Wait for an observed or otherwise known condition with `page.wait()`. Keep the action, wait and result in one script whenever the next step is clear.
- Return a compact task summary beside the script result when the agent may observe it. Include the task ID, page labels, opener relationships and newly opened pages. A popup never redirects later calls on the original handle. Report a blocked fourth tab explicitly. While the owner has control, suppress the entire summary.
- On an uncertain click, check `browser.tabs()` and take a new snapshot before choosing the next step. Do not repeat the click to recover a missing receipt. Prefer a fresh observation in the current task over restarting the browser.

For example, a previous snapshot showed a details button at `@21`. Its link may open a popup. The action reports immediate popups, and the next call can discover later arrivals through `browser.tabs()`.

```ts
const orders = browser.page("p1")
const receipt = orders.click("@21")
const popup = receipt.popups[0]
if (popup) return browser.page(popup.label).snapshot()
return { pages: browser.tabs(), current: orders.snapshot() }
```

A possible task summary for a popup follows. It travels alongside the script's return value. The agent can pick up `p2` without a separate discovery call.

```json
{
  "task_id": "t7",
  "state": "ready",
  "tabs": [
    {"label": "p1", "openedBy": "agent"},
    {"label": "p2", "openedBy": "site", "opener": "p1"}
  ],
  "newPages": ["p2"]
}
```

### Page scripts and DevTools methods

The owner chose to expose `page.evaluate()` and `page.cdp()` in 1.0, for parity with ego-browser's escape hatches. An earlier version of this brief kept both internal. They run through the same task, client, Pause, revocation and `owner_control` checks as a click, count as an input and are never logged. DroidPod opens no debugging port. `page.cdp()` refuses methods that reach past the page, such as the `Browser`, `Target` and `Fetch` domains, local files and downloads. The [contract](../android-app/BROWSER_RPC.md#scripts-and-devtools-methods) has the limits.

**The trade-off.** An agent that runs a page script or a DevTools method before a handoff can leave a listener or observer behind in that page. It stays during Take Control, can read what the owner types there, passwords included, and can send it away or hold it until the return. DroidPod blocks new calls during the handoff and cannot find or remove what an earlier one left. Both functions also read what `sensitive_field` withholds, and `page.cdp()` can copy the cookies of every signed-in site in the shared profile. Pairing a client therefore means trusting it with every sign-in made in this browser. An owner with doubts opens a new tab during the takeover for the password, which starts without the scripts of the agent's page. Only **Clear site data** also removes what an agent changed in a site's storage.

### Returning and finishing

An agent requests a manual step through `request_control` with the task ID and selected page label. Only the owner can explicitly return the task. After return, `status` identifies the surviving page the owner handed back. Require a new snapshot before the next agent input. If the tab was lost, report that fact. Never infer return from a message, redirect or network reconnection.

Track who opened each tab. Reject agent attempts to close an owner-opened tab. If any remain at release, hand them to the authenticated owner for a decision before freeing the profile. Ordinary release closes the agent's remaining tabs and site popups. Never discard owner work to make room for another tab.

## Pairing and access away from home

Use the existing [Pickle Device Flow](../docs/agent-setup.md) and [owner sign-in](../docs/setup.md#take-control). Consent forms issue an owner session only when the user selects **Remember this browser**. Direct sign-in on `/take` with a pairing code or passkey starts a session of up to 30 days. Show that duration before sign-in. Encourage setup and a test sign-in from Safari before the owner leaves the phone at home.

There are three independent kinds of access.

| Access | What it allows |
| --- | --- |
| Pickle's MCP authorization | Pairing with the six-digit code gives every client all nine tools. Permission decisions belong to the agent. There are no target-specific scopes, per-client profiles or script approvals. TypeScript preflight is mandatory on each run and save. |
| DroidPod owner session | The owner may claim or end a pending task after confirmation. The current [owner session lifetime](../tsfunnel/owner_session.go) is up to 30 days. |
| Website login inside Chromium | Website state stays in the Android browser profile. Safari displays pixels and sends input. It never receives the site's cookies or runs the site's HTML. |

If an in-app browser lacks the owner cookie, offer **Open in Safari** or copy the link to the previously paired browser. Allow a same-origin continuation for a valid strict cookie after a cross-site link. If the owner session has expired, use a previously registered passkey or the private pairing-code flow. An owner without either option may have to wait until they are home. Never substitute an agent token, a chat code or possession of the link. Tailnet Only requires the owner's browser and the agent to have a route to the device.

## Who can see and do what

The server owns the state. One handoff covers every tab and popup sharing the task's profile. Only one owner connection may send input. The owner views one selected tab at a time.

| State | Agent access | Owner action or transition |
| --- | --- | --- |
| Agent active | Operations for the active client | Agent requests help or owner requests takeover. Suspend operations on this browser task immediately. A pending invitation leaves the phone available. |
| Waiting for owner | Browser task status only | On confirmation block agents globally, cancel and drain existing work. Require an authenticated confirmation before sending any frames. An expired or declined invitation ends agent work without granting any new access. |
| Owner active | Status only | Owner sees the live tab. Explicit return closes the viewer and permits a new agent snapshot. End closes the task. |
| Disconnected | Status only | Freeze input and discard queued frames. Reauthenticate and explicitly reconnect to the same live tab, or explicitly end the task. Expiry keeps the hold in place. |
| Ended | No access to this task | Invalidate the handoff and release resources. Preserve owner-opened tabs for owner disposition on agent release. Owner **End task** closes all tabs and allows fresh tasks. A disconnect alone keeps the hold across restarts. |

**No automatic return.** A timeout, backgrounded Safari tab, dropped socket, revoked client, expired owner session, renderer crash or server restart can never give Pickle control. Pause, client revocation and Revoke All interrupt active streams and input immediately. Revoke All also signs out owner sessions and removes registered passkeys. Resuming the server does not resurrect a handoff. If the original tab was lost, say so and require a fresh task.

**No observation during owner control.** Apply the block to all clients, in-flight calls, scripts, other tabs, screenshots, cached handles and delayed results. Cancel outstanding work and invalidate existing references before the first owner frame. What an agent left in the page with `page.evaluate()` or `page.cdp()` is the exception. It survives into owner input, as described under [Page scripts and DevTools methods](#page-scripts-and-devtools-methods). If exclusive control cannot be established, refuse takeover. Never replay an input with an unknown outcome.

**Protect sign-in.** Redact credentials and sensitive fields from the output of every action except `page.evaluate()` and `page.cdp()`. Keep the agent paused on authentication pages and sensitive popups until the owner has left them and explicitly returned control. Preserve the phone-wide hold during owner control, including notification reads, files and webhook delivery. Withhold notifications received during control from later feeds. Tell the owner what may still be visible on the page or in an app after return.

## Implementation

Use the [1.0 agent contract](droidpod-1.0.md#the-mcp-surface) and the [shared handoff rules](take-control.md#handoff-rules).

- **Agent.** Use `run` with the `browser` or `both` target and the `browser` and `Page` methods. Use `help` for discovery, `screenshot` for images and `status` for recovery. End the current script before calling `request_control`. Return an invitation immediately. On return, recheck the live task and fetch a fresh snapshot.
- **Owner.** Extend the existing `/take` viewer. Resolve the task and target on the server. Bind the request to the client, task, authorization generation and expiry. GET is inert. Recheck the owner session, origin and CSRF protection on state changes. Confirm the actual site and client before opening the stream.
- **Transport.** Reuse the authenticated HTTPS stream and existing optional direct connection where supported. Measure frame latency and bandwidth on both Funnel and Tailnet Only. Drop superseded frames and bind input to the tab, document and viewport generation. Reject stale input after navigation, resize or reconnect.
- **Android.** Use [Gradle and Java 17](droidpod-1.0.md#android-distribution). Keep Cefrium 0.23.0 behind `ManagedBrowserEngine` and consume the upstream AAR without self-mirroring. Use off-screen rendering and native pointer, wheel and IME events. Retain the `minSdk 28` phone build where the engine is unsupported. Keep the browser runtime independent of the Android activity. Use the existing sealed app link for internal communication. Measure frame throughput and contention with phone calls. Never expose a debug listener, raw loopback route, Android screenshot or general input endpoint to the viewer.
- **Privacy.** Keep owner UI and handoff routes inaccessible to the agent, including navigation from managed tabs. Protect DroidPod's own host, local services and sensitive destinations. Preserve screen and pixel guards. Keep frames in memory, disable caching, and exclude URLs, page content, keystrokes, credentials and request identifiers from logs. Retain only approved activity metadata.

## Evidence and release gates

**Observed in the lab.** The local standalone ARM64 experiment (Cefrium 0.23.0, Chromium 158) passed 21 checks on one POCO X3 Pro running Android 17. It rendered different desktop and mobile layouts, accepted Korean text, handled a trusted click and retained form state across resizing. Across two 90-second trials, each had 19 DOM replies, 17 while the display was off. The live trial loaded Naver mobile over HTTPS while the screen was off. USB power, a short foreground service and a partial CPU wake lock were present. Profiles were ephemeral. The lab did not stream to Safari or connect to Pickle.

**Ship only after the following checks pass.** Record the device, OS, network, latency, failures and recovery for each run. Use synthetic credentials for automated tests.

- [ ] **Away from home.** From a real Pickle conversation on an iPhone using cellular data, open the owner page in Safari, complete a test sign-in and return the same tab. Confirm Pickle can continue without touching or waking the Android display. Repeat with a reachable Tailnet Only setup.
- [ ] **Continuity.** Continue a task across fresh VMs, navigate, trigger immediate and delayed popups and exercise the tab limit. Verify a stale reference, closed label, wrong task or wrong client cannot operate another page. Cover owner-opened tabs and the page selected on return.
- [ ] **Control integrity.** A chat preview, copied link, agent bearer token, second client and stale viewer cannot claim control or receive frames. Interrupt an active script and prove that no late callback, screenshot or other tab exposes the owner's test input. Observers left by `page.evaluate()` or `page.cdp()` are a known exception and cannot pass this check. Verify no duplicate submission after a connection loss.
- [ ] **Recovery.** Exercise in-app browser cookie separation, expired owner sessions, network switching, closing Safari, Pause, each revocation path, a renderer crash and process restart. Confirm the documented state and recovery action each time.
- [ ] **Usability.** Complete Korean input, correction, scrolling, pinch zoom, clicking and a sign-in popup on a mobile screen against both viewport presets. Check the visible origin and recipient before return. Verify blocked local-only authentication has a clear exit.
- [ ] **Persistence.** Verify that a second client gets `busy` during a task, can reuse a login after **End task**, and gets a clean profile after **Clear site data**. Test sustained screen-off work, Android idle restrictions, memory pressure and simultaneous ordinary phone use. A browser crash must leave phone MCP available.
- [ ] **Distribution.** Validate a signed APK per ABI, release size, in-place update, all three phone ABIs (`arm64-v8a`, `armeabi-v7a`, `x86_64`) and existing Android 9 phone functionality. The lab used ARM64, Android 10+, Gradle, JDK 25 and an Android 17 renderer workaround. The standalone debug APK measured about 196 MiB. Verify each supported browser configuration separately. Where the engine cannot ship, report browser unavailability and keep phone features working. Check the [300 MiB updater limit](../android-app/src/me/hyunseob/droidpod/Updater.java), engine patch cadence, license obligations, localization and existing security tests before release.

**Next experiment.** Connect one off-screen tab to an authenticated Safari viewer through the existing listener. Drive a synthetic Korean sign-in form over cellular data. Disconnect halfway through typing, reconnect, submit once and explicitly return control. Demonstrate that the agent receives only the post-login state. This is the smallest test of the required product experience.
