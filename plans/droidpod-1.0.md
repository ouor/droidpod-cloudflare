# DroidPod 1.0 design

> **Historical.** Shipped in v1.0.0; see [docs/](../docs/) for current behavior.

**Working draft · 2026-12-23 · Baseline [7728e1d](https://github.com/HyunSeob/droidpod/commit/7728e1d2cd62e316e994145396523ecb67e471de)**

A Pickle user leaves an Android phone at home. From an iPhone they can ask for a result, handle a private step themselves in Safari and let Pickle finish the task. The agent learns one scripting API for Android and the web. The owner installs one APK. There is no companion app, PC, new relay service or Chromium build farm.

The 1.0 goal is to make that experience reliable enough to keep the public contract stable. This document records the 1.0 architecture and remaining release checks. The [current tool guide](../docs/tools.md) describes what works today.

## What changes

| Area | Today | 1.0 direction |
| --- | --- | --- |
| Agent interface | 25 tools plus script functions | One way to perform ordinary actions, from a single tap to a saved workflow. Nine tools including management. |
| Runtime | Synchronous JavaScript in Goja | TypeScript is the single 1.0 script language. Check the entire script on the phone before running it. Type annotations are optional. |
| Android | Accessibility, notifications, clipboard and files | Preserve those capabilities. Installed browsers follow the same rules as other apps. |
| Web | Off-screen Chromium tested in a separate lab | Ship a managed [DroidPod Browser](droidpod-browser.md) with desktop and mobile layouts on supported devices. |
| Human input | [Take Control](../docs/setup.md#take-control) operates the physical phone | Extend the [same owner experience](take-control.md) to a live browser tab without waking the Android display. |

**Decisions for 1.0.** One nine-tool catalog replaces 0.x for every client. Every run uses checked TypeScript. Existing tokens retain their authority and require explicit owner consent for browser access. Browser support includes same-tab handoff.

**Implementation order.** Phase 1 embeds the compiler and tests preflight against the existing phone operations. The Gradle migration proceeds in parallel. Phase 2 replaces the MCP handlers, discovery and caller guides together. Until that cutover, 0.x handlers stay unchanged. The internal test path does not expose a second catalog.

## The first task

Pickle receives “Where is my latest order?” on a freshly paired device. It should be able to complete the task with the advertised tools alone, even if the client cannot read MCP resources.

1. Check `status` for the API version, available targets and any owner hold. Use `help({topic: "browser"})` only if the method is unfamiliar.
2. Call `run` with the browser target. Open the orders page in desktop mode because the mobile site omits the delivery details. Keep the task ID and page label alongside the compact snapshot.
3. If sign-in is required, stop. Call `request_control` for this browser task. Send the owner the link and a short explanation. Do not ask for credentials or hold an MCP request open.
4. The owner authenticates in Safari, checks the client and site, takes control, completes sign-in and explicitly returns the same tab. If Safari disconnects, reconnect to the held task. A chat message cannot release it.
5. Pickle confirms return through `status`, takes a fresh snapshot of the returned page, extracts the delivery status and releases the task. A subsequent task by any paired client can reuse the login while the site session is valid.

### One task across short runs

Use the interaction pattern of ego-browser. Group known steps in a single call, wait for the expected result, and return just enough information to decide what to do next. Each run starts with fresh script variables. The server keeps the task, pages and site session across runs.

These examples use a synthetic shop. The runtime wraps the submitted body in a function so top-level `return` works. The first call needs no type annotations.

```json
{
  "target": "browser",
  "code": "const page = browser.open(args.url, {mode: 'desktop'}); return page.snapshot()",
  "args": {"url": "https://shop.example/orders"}
}
```

Suppose the result identifies task `t7` and page `p1`. After the owner returns control, use the label reported by `status` and read that page again. A sign-in popup may have closed or changed the selected page.

```json
{
  "target": "browser",
  "task_id": "t7",
  "code": "return browser.page('p1').snapshot()"
}
```

The new snapshot shows a delivery button at `@21` and the fixture has a known result field. In the next `run` on `t7`, click, wait and read in one round. Return only the text.

```ts
const page = browser.page("p1")
const field = { css: "[data-delivery-status]" }
page.click("@21")
page.wait(field, { state: "visible", timeout_ms: 5000 })
return page.readField(field)
```

If the user also requested a note, one `run` with `target: "both"` and the same `task_id` can use that page and the phone before release. This example assumes a fixture with a field named “Note”.

```ts
const delivery: string = browser.page("p1").readField({css: "[data-delivery-status]"})
phone.openApp("Notes")
phone.wait({hint: "Note"})
return phone.type(delivery, {target: {hint: "Note"}})
```

See the [browser task and page rules](droidpod-browser.md#the-script-experience) for popups, reference lifetime and recovery. The [TypeScript design fixture](script-api.d.ts) describes the subset exercised here. The 1.0 namespaces are unavailable on 0.x.

## The MCP surface

Keep the existing authenticated Streamable HTTP endpoint. Advertise the same nine tools on every connection. A typical task needs only `run`, optional `help` and a visual fallback. Keep actions with different output formats or lifetimes explicit.

| Tool | 1.0 contract |
| --- | --- |
| `run` | Exactly one of `code` or saved `name`. Inline code declares `target` as `phone`, `browser` or `both`. A saved script carries its declared target. Supply `task_id` to continue browser work. Accept `args` and optional `timeout_ms`. |
| `help` | No arguments lists available namespaces. A topic returns signatures, selectors, defaults, errors and one short example. Works without an execution lease. |
| `screenshot` | Return an MCP image for one target, with dimensions and a short-lived reference. Identify the browser task and page explicitly. Never mix phone and browser coordinates or return owner frames. |
| `status` | Report capabilities, availability, pending request and recovery state. During owner control reveal only the hold. |
| `scripts` | List, get, save or delete named scripts directly. Running by name belongs to `run`. |
| `request_control` | Create a short-lived invitation for one target. For a browser, bind the task and page shown to the owner. Only the authenticated owner can take or return control. |
| `release` | Relinquish the caller's phone lease or finish its work on the identified browser task. Preserve site data and [owner-opened tabs](droidpod-browser.md#returning-and-finishing). Cannot release an owner hold. |
| `files` | Keep client-bound file transfers and existing size, destination and retry rules. No browser upload or download in this release. |
| `update` | Preserve the zero-argument signed update flow, owner switches and restart behavior. |

### One vocabulary

A script can use only the targets declared for that run. Missing methods should produce a focused hint with the closest valid signature. Publish the same guide through `droidpod://script-api`. Keep the complete reference out of every tool description.

| Current operation | 1.0 equivalent |
| --- | --- |
| `phone_get_tree`, `phone_wait`, `phone_read_list` | `phone.read()`, `phone.wait()`, `phone.readList()` |
| `phone_click`, `phone_type`, `phone_scroll`, `phone_drag`, `phone_pinch`, `phone_key` | Corresponding methods on `phone`, including `phone.click()` and `phone.type()` |
| `phone_global_action`, `phone_open_app`, `phone_open_url`, `phone_list_apps` | `phone.globalAction()`, `phone.openApp()`, `phone.openUrl()`, `phone.apps()` |
| `phone_notifications`, `phone_reply_notification`, `phone_clipboard` | `phone.notifications()`, `phone.replyNotification()`, `phone.clipboard()` with existing restrictions |
| `phone_script`, `phone_run_script`, `phone_scripts` | `run` by code or name, and `scripts` for management |
| `phone_status`, `phone_screenshot`, `phone_request_control`, `phone_release`, `phone_files`, `phone_update` | Corresponding dedicated tools above |
| Managed Chromium | `browser.open()`, `browser.tabs()`, `browser.page(label)`. The returned `Page` owns navigation, observation and input. |

Keep familiar verbs on `phone` and `Page` where semantics agree. Both offer `find`, `readField`, `click`, `type(text, options)`, `scroll` and `wait`. Phone uses an accessibility tree and node IDs. A page exposes a viewport snapshot and web selectors. `phone.openUrl` uses Android's installed handler. Only the managed browser creates a `Page`.

### Extending the script API

Add a method to the object that owns its state. A page action must resolve its own page even if a popup takes focus. Keep task management on `browser`, Android actions on `phone` and owner authorization outside the script. Do not add a second spelling for an action on a global “current tab”.

1. Define the receiver, parameter and result types, defaults, target, input effects, handle lifetime, errors, retry guidance and a working example together. Generate host bindings, validators, declarations and focused help from the same definition. Keep authorization and state checks in the host.
2. Expose only available operations for the selected targets. `help({topic: "browser"})` lists task and page methods. `help({topic: "page.click"})` returns the signature, accepted targets, popup receipt and stale-reference recovery. Clients without resource support get the same information.
3. Add optional fields or new methods without changing established defaults. Tie declarations to an API revision. Check examples, saved workflows and older clients before changing a signature, result or side effect. A change in authority requires fresh consent.
4. Test extensibility with a hypothetical dropdown action. Adding `page.selectOption` should touch the page contract and implementation, generated help and tests. It must require no new MCP tool, task type or script entry point. Future frame, keyboard or pointer APIs can follow the same pattern. They are outside the initial commitment.

### Results and recovery

Keep `ok` separate from input delivery. A read can succeed with `outcome: "not_sent"`. A failed run may already have sent inputs. A script cannot roll them back.

```json
{
  "ok": false,
  "outcome": "sent",
  "stage": "execute",
  "calls": 3,
  "mutating_calls": 1,
  "failed_call": "page.click",
  "error_code": "ambiguous_selector",
  "hint": "Read the current tab and choose one ref. Do not repeat earlier steps."
}
```

- Report source position for syntax errors before any host call. Report validation failures at the failing step. A declared type cannot guarantee that an element exists.
- Stop immediately on uncertain delivery, a guard failure, Pause, revocation, owner intervention or cancellation. On `unknown`, inspect fresh state before deciding what remains. Never replay the whole run automatically.
- Keep results bounded. Return the requested value, counts and actionable errors. A browser failure must never trigger the existing physical-screen summary. Discard delayed results when ownership changes.

## Execution and trust

### Type checking before execution

**Required for 1.0.** Every inline and saved script uses TypeScript, including plain-looking code such as `return phone.click({text: "Search"})`. There is no language switch, unchecked retry or caller-controlled compiler configuration. Type inference keeps short scripts short.

1. Check the request, caller, Pause and owner hold. Build an in-memory program with the declarations for the selected targets, supported standard library and immutable `args`. Infer JSON shapes from supplied arguments for inline code. For saved code, validate values against its stored argument contract. Omit DOM, Node and unavailable target globals.
2. Check the whole function body for syntax and semantic errors before acquiring new leases, starting Chromium or issuing any phone input. Use strict null checks and checked indexed access. Reject attempts to suppress diagnostics. Keep lint separate. Bound compilation time, memory and diagnostics. Failure or cancellation of the checker stops the call before execution.
3. Transform the exact checked source. Recheck pairing, Pause and the owner hold before reserving all targets. Execute in a fresh VM. A changed script, argument contract, API revision, available declarations or compiler configuration invalidates a cached check. Cache only immutable check results, never a device state, VM or page handle.
4. Validate dynamic values and device safeguards at every host boundary. Type assertions cannot establish that a target exists, that a reference is current or that the owner has returned control.

For example, a typo after a valid action must prevent **both** calls.

```ts
phone.click({text: "Send"})
phone.clik({text: "Done"})
```

```json
{
  "ok": false,
  "stage": "typecheck",
  "executed": false,
  "outcome": "not_sent",
  "calls": 0,
  "mutating_calls": 0,
  "error_code": "type_error",
  "diagnostics": [{"line": 2, "column": 7, "message": "Property 'clik' does not exist on type 'Phone'. Did you mean 'click'?"}]
}
```

Use one-based positions in the submitted body, excluding the wrapper. Return bounded diagnostics directly to the caller. Keep source and argument values out of logs.

**Compiler.** Embed the TypeScript compiler through [github.com/HyunSeob/libtsgo v0.2.0](https://github.com/HyunSeob/libtsgo/tree/v0.2.0) (Apache-2.0) in `tsfunnel`. It checks the full program and emits ES2018 JavaScript with native BigInt literals directly from that program for [Goja](../tsfunnel/script_engine.go). There is no esbuild dependency. The [checker](../tsfunnel/ts_checker.go) uses an in-memory filesystem with the [Goja-specific ES2020 declarations from `gojalibs`](https://github.com/HyunSeob/libtsgo/tree/v0.2.0/gojalibs), strict mode, checked indexed access and skipped library checks. Resolution cannot reach the phone's files or the network.

Share parsed library and host declarations. Reuse a program template per target set, argument type and API revision. Key successful compilations additionally by the full source hash. The cache is local to a server with fixed compiler options. Each request still validates saved arguments, checks the owner hold and reserves targets independently. A fresh VM receives the current frozen arguments. Phase 1 limits source to 32 KiB, reports at most eight diagnostics and gives compilation including queueing a two-second budget. Run the compiler single-threaded and poll cancellation inside recursive type instantiation and type comparisons. Limit each submitted parse to 25,000 steps and 256 nested type or assignment levels. Limit each checker to 25,000 types, synthesized symbols and instantiations combined and 250,000 type elements. Allow 64 KiB per literal expansion, 4 MiB in total and 512 KiB of emitted JavaScript. Discard interrupted checkers and cache only successful results. Deadline expiry, diagnostic suppression directives and dynamic code construction all fail closed.

Keep synchronous calls, disabled source-map loading, bounded output conversion, regexp limits and owner stop. Accept a script body with no external modules, filesystem, arbitrary networking or page globals. Disable dynamic code construction so scripts cannot introduce unchecked code after preflight. Isolate the automation runtime from site code. Browser methods alone reach the engine through controlled operations. `page.evaluate()` and `page.cdp()` are among them in 1.0, for parity with ego-browser. Their script is a plain string that preflight does not check, and it runs in the page, never in Goja. The cost is that an agent can leave a page observer behind that watches the owner during Take Control. See [Page scripts and DevTools methods](droidpod-browser.md#page-scripts-and-devtools-methods).

### Pairing and agent permissions

The agent decides which actions the user has authorized. DroidPod has no tool-side permission tiers. Pair once using OAuth with PKCE S256 or Device Flow and the phone's six-digit code. Consent explains that every paired client can use all nine tools, both targets and the shared browser's signed-in sites. Omitted, default and arbitrary OAuth scope requests all produce the same `droidpod` grant. Pairing does not contact Chromium or reserve a task.

Inline and saved `run` calls and `scripts` operations need no separate approval. Every run and save must pass TypeScript preflight. Pause, client revocation, Revoke All, owner-only Take Control, Protected UI (including the pairing code and own host), Sensitive App Guard, lock screen rules and `sensitive_field` still apply. The owner can disable the browser or clear its site data on the phone.

### Coordinating the phone and browser

Replace the [unconditional phone lease](../tsfunnel/script_tools.go) with explicit reservations. Browser-only work must leave the physical screen alone. For `both`, try the phone first, then the browser task, and roll back a new reservation on contention before executing any instruction. Never drop a lease held before the attempt. Check target, Pause, task ownership, generation and revocation at each host call and immediately before dispatch. Recheck before delivering results.

Share the existing owner session, authenticated viewer and persistent exclusion of agents. An invitation alone cannot block the whole device. While a browser invitation is pending, suspend that browser task. On owner claim, block agent access across both targets and stop file access and notification webhooks as in phone takeover. Drain outstanding work before the first private frame. Explicit return permits fresh observations for a still-paired client. See [handoff rules](take-control.md#handoff-rules) for disconnect and recovery.

Keep the sealed local link, screen and pixel guards, lock-screen rules, protected apps, own-host restrictions and metadata-only activity log. Do not log source, arguments, page data, credentials, target URLs or images. Preserve Pause and both revocation paths. A renderer failure must leave phone MCP usable.

## Migration and release

### One cutover

1. Replace the [0.x tool catalog](../contract/tool-actions.txt) in one release. There is no dual catalog, per-client version switch or legacy JavaScript runtime in 1.0. A call to an old name stops at preflight with `executed: false`, `outcome: "not_sent"` and zero host calls. Tell the agent to refresh discovery, consult `help` and use the [replacement operation](#one-vocabulary). For example, direct `phone_click` callers to `run` with `target: "phone"` and `phone.click(...)`. Never translate and replay a call.
2. Existing and refreshed tokens for paired clients also have full access. Retire old scope, script approval and browser client records. Revoked clients remain revoked. A stale profile ID or an unavailable browser must never prevent pairing.
3. Keep unmigrated saved JavaScript available for inspection. Reject a run by name at preflight even if the old body happens to be valid TypeScript. Explain how to retrieve the source with `scripts`, use the new namespaces, declare targets and an argument contract, and save the checked revision. Never rewrite it silently or acquire a lease during failed migration.

### Android distribution

Build the Android app with Gradle and Java 17. Keep `minSdk 28` for the phone. Isolate Cefrium 0.23.0 behind `ManagedBrowserEngine` and use the upstream distribution without self-mirroring its AAR. On Android 9 and any OS or ABI without a supported renderer, report the browser as unavailable and keep phone operations and phone Take Control working independently. See the [browser release checks](droidpod-browser.md#evidence-and-release-gates).

### Evidence behind the runtime choice

The POCO X3 Pro on-device compiler probe measured the ES2020 configuration with ES2015 output. The binary figures compare stripped Android ARM64 builds with and without the compiler.

| Measurement | Observed |
| --- | --- |
| Cold start and first check | ~57–61 ms |
| Warm check and emit, p50 | 4.6 ms |
| Emit alone, p50 | 0.65 ms |
| Live heap after GC | 5.3 MiB |
| ARM64 binary increase | +22.1 MiB raw, +4.1 MiB deflated |

These are single-device observations. The live heap excludes transient peaks. The deflated delta does not predict the installed size of an uncompressed native library. Repeat on the supported ABI matrix, including peak memory, cancellation latency and signed APK size.

### Remaining validation

| Question | How to decide |
| --- | --- |
| Does the smaller tool set help Pickle? | Compare like-for-like tasks below. Measure model tokens separately for each client. The baseline full `tools/list` response was 51,949 JSON bytes. |
| Where can Chromium ship? | Produce signed builds and verify install, upgrade, renderer isolation and independent phone operation. Publish an OS and ABI matrix before promising support. |
| Can old clients recover safely? | Test stale discovery, agent guidance, saved-script migration and the full-access upgrade for existing pairings. |

### Acceptance checks

- [ ] **Agent experience.** Compare 0.x and 1.0 with the same client, model, prompts and initial state. Test a cold start without MCP resources, one tap, a long list, a saved task, a mixed task and recovery from a bad selector. Record first-try success, total calls, tokens including help, latency and duplicate actions. A smaller catalog alone does not establish improvement.
- [ ] **Type checking.** Test inferred and annotated code, saved scripts, misspelled methods after valid inputs, wrong argument types, absent targets, missing array elements, cancellation and cache invalidation. On preflight failure assert zero host calls and no new lease.
- [ ] **Contract.** Cover every row above, including clipboard, image coordinates, notification reply idempotency and file handles. Follow [MCP API design](../docs/development.md#mcp-api-design). Test the published schema, script wrapper, Go and Android handlers together, including existing fixtures, generated help, examples and migration guides.
- [ ] **Trust and recovery.** Test both OAuth flows, arbitrary and omitted scopes, refreshed tokens, target contention, shared sign-ins, stop, revoke, Pause and restart. A second client cannot observe private input or resume a stale task.
- [ ] **Browser.** Pass the [browser release checks](droidpod-browser.md#evidence-and-release-gates) with a real Pickle conversation and Safari over cellular data. Exercise desktop-only controls, Korean input, a popup, a dropped connection and next-day login reuse.
- [ ] **Distribution.** Test a signed in-place upgrade across the supported device matrix. Preserve phone functionality on Android 9 and the three shipped ABIs. Resolve the Chromium support matrix, APK size, notices and patch process. Check localization, Go race tests, JVM and Robolectric suites.
- [ ] **Version decision.** Confirm stable names, compatibility policy and multi-device results against [Versions and releases](../docs/development.md#versions-and-releases). Keep incomplete work off the daily release branch. No version bump or release follows from this draft.

**First implementation test.** [TestTSPhoneWorkflow](../tsfunnel/ts_checker_test.go) exercises the current phone host through a recording bridge. The valid body sends two clicks. The typo on line 2, column 7 must leave the bridge and lease counter untouched. At the Phase 2 cutover, repeat through public `help` and `run`, including failure recovery and owner interruption.
