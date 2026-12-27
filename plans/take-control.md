# Remote Take Control

**Product direction · 2026-12-23 · Phone available · Browser planned for [DroidPod 1.0](droidpod-1.0.md)**

An owner away from home can step into a task on their Android device from a personal browser, finish a manual step, then choose whether the agent continues. Phone control is available today through [the owner page](../docs/setup.md#take-control). [DroidPod Browser](droidpod-browser.md) will use the same handoff for a managed tab and requires it at launch.

## One experience, two targets

Pickle stops at a step it cannot complete. The owner opens a link in Safari, checks the requesting client and target, then taps **Take Control**. They see the current screen, tap, scroll and type. Explicit return lets that client continue from a fresh observation. For a browser task, **End task** closes every tab and invalidates the task. Any paired client can start a fresh task with the saved sign-ins. **Clear site data** on the phone removes those sign-ins. The owner can also start from the authenticated owner page without a request. In that case there is no client to return to.

| Target | What the owner operates | Boundary |
| --- | --- | --- |
| Phone | The physical Android display through guarded capture and accessibility input | App switches affect the real phone. The authenticated owner can operate DroidPod and apps protected from agents. Respect the lock screen, capture consent and Android secure surfaces. |
| Browser | The existing off-screen Chromium tab and its popups | Reserve the whole profile. Keep the display off. Never send input to Android or silently switch to Phone when a site opens an external app. |

Share owner authentication, handoff state, reconnect behavior and viewer controls. Each target supplies its own frames, input mapping and safety checks. Pairing with the six-digit code covers both targets and all tools. The agent handles permissions. Only the owner can claim or return control through `/take`. Installed browsers keep ordinary Android accessibility support. No extra app, PC or relay is required.

## Handoff rules

- A request may return a pending status and link immediately. A link preview, the link itself or an MCP token cannot claim control. Confirm the target with an authenticated owner before showing frames. Only one viewer may send input.
- Before the first owner frame, block agent observation and input across clients and both targets. Stop scripts, drain in-flight operations and discard stale results. Keep owner frames out of agent screenshot and file caches. Retain the existing block on file access, notification reads and webhooks. Withhold notifications posted during control from later feeds.
- A disconnect freezes control. Require explicit reconnection or an owner decision. Once claimed, the hold survives session expiry and restart. Explicit **End task** cancels the task without resuming it. Pause and revocation interrupt access. Preserve Revoke All and local recovery.
- On return, invalidate old references and queued input. Resume with a new observation. Never retry an action whose outcome is unknown. A paired client cannot use the owner's session.

## Existing phone implementation

The [phone invitation](../docs/tools.md#owner-handoff) expires after ten minutes. Only the owner can claim control. The [persistent hold](../tsfunnel/take.go) survives the short [screen lease](../tsfunnel/lease.go) and covers operations outside that lease. The [viewer](../tsfunnel/take_view.go) supports direct owner sign-in, reconnection and explicit return. See [owner access](../docs/security.md) for how owner permissions differ from agent permissions.

## Browser integration

Keep the stream and owner authentication shared. Bind the target on the server at invitation or confirmed direct selection. Use separate frame and input handlers. Route managed tab frames and gestures through [`ManagedBrowserEngine`](droidpod-1.0.md#android-distribution). Keep the phone viewer available on devices without that engine. A browser task has no Android Home, Recents or wake action. Keep the target fixed until the session ends. Never fall back to the physical phone when a tab or renderer disappears.

On explicit browser return, provide the original paired client with the [task ID and surviving page label](droidpod-browser.md#returning-and-finishing) only after the hold has lifted. Require a fresh snapshot. Never resume the interrupted script automatically.

Test [same-tab sign-in and recovery](droidpod-browser.md#evidence-and-release-gates) over cellular data while the physical display stays off. Repeat the existing phone tests for protected apps, the lock screen, interrupted input, dropped connections, Pause and revocation. A browser deployment must preserve the ability to use phone Take Control independently.
