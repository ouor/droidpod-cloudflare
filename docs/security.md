[DroidPod](../README.md) / [Documentation](../README.md#documentation)

# Security and privacy

## Before you pair

- Use a spare phone with only the accounts you want to share. An agent can read
  private messages and follow misleading instructions in apps or notifications.
- Choose [protected apps](#sensitive-app-guard) and review the permissions on
  the consent page. **Revoke untrusted clients before upgrading.**
  Existing tokens gain full access, including previously read-only tokens.
  Read about [browser access](#managed-browser) before signing in to a site.
- Check [network access](#network-access). Public Funnel exposes the endpoint
  to the internet by default. An optional [webhook](webhook.md) sends notification
  content to a destination you configure.
- To [stop an agent](#stop-access-and-review-activity), tap **Pause** on the phone.
  An action already sent to Android can still take effect.

## Authentication and permissions

Clients register dynamically. `/mcp` requires an OAuth access token issued
through the authorization-code flow or [Device Flow](https://www.rfc-editor.org/rfc/rfc8628.html).
There is no static key. Authorization codes require a `code_challenge` with
`code_challenge_method=S256` (otherwise HTTP 400) and a matching `code_verifier`.

- **Pairing.** Enter the six-digit code only on the phone’s HTTPS consent page.
  MCP cannot read the code or operate or capture DroidPod’s screen. A clipboard write can still replace text on the main screen. The server compares codes in constant time.
  Five wrong attempts lock pairing globally for 30 seconds. Each further failure doubles the
  delay up to 15 minutes, even across restarts. Tap **Unlock** under the code
  just before pairing to reset the count. Regenerating the code leaves paired clients connected.
- **Access.** Both flows issue one `droidpod` grant regardless of the requested scope.
  All paired clients can operate both targets, change scripts, read files shared
  with DroidPod and use notification buttons. Permission decisions belong to the agent.
- **Tokens.** The phone stores SHA-256 hashes of tokens and client secrets.
  Access tokens expire after 30 days, refresh tokens after 90 days of inactivity.
  Refresh rotates the token with a 60-second retry window. Clients registered
  with a `client_secret` must supply it at the token endpoint.

## Stop access and review activity

**Pause** blocks MCP (`503 server_paused`), agent commands, token issuance
and refresh until **Resume**, even after reboot. **Revoke All** deletes registrations,
tokens, pending authorizations and registered passkeys, ends Take Control and signs out all owner browsers.

Enable **Home → Access & Protection → Volume Down pause** (off by default),
then press Volume Down twice within 0.4 seconds. Volume still changes. The shortcut never resumes access. Test it
before relying on it, especially with the screen off. Android may warn about key
access even when disabled. DroidPod requests events only while this shortcut
or black screen mode is enabled, ignores other keys and never consumes them.

**Recent activity** is visible only on the phone. It records client identity
(filtered name and ID prefix), tool, time, duration, outcome, fixed error codes,
saved script name and step count. It excludes arguments, screen and notification
content, typed text, apps, links and code. Separate limits retain 400 changes or
inputs, 100 other calls, 100 access changes and 20 failed pairing attempts.
Older entries may remain until compaction (at most 1,240 lines). Revocation,
restart and node reset preserve the log. **Clear** deletes it.

## Network access

[Public Funnel](setup.md#network-mode-public-funnel-or-tailnet-only) relays encrypted
traffic. Tailnet Only closes the public listener. Both modes terminate TLS on the
phone and expose the hostname in Certificate Transparency logs. Anonymous `/health`
returns only `{"ok":true,"service":"droidpod"}`. The app and server use encrypted
loopback connections with a fresh secret each launch. Neither remote clients nor
webhooks can reach these ports.

Request bodies are limited to 64 KiB for OAuth and 1 MiB for MCP. Body reads have
30 seconds, HTTP/1.x headers and TLS I/O 10 seconds each. Certificate lookup can
outlast that timeout. Limits are 256 connections, 256 handlers and eight streams
per HTTP/2 connection. Idle connections close after two minutes. Event streams
and running tools have no overall server deadline.

## Script permissions

Every save and run requires [TypeScript preflight](scripts.md) before execution.
All clients can edit shared scripts. A local deletion checks the displayed code hash.
Pause, revocation, owner takeover, an unknown outcome or a nested protection
refusal stops a run. **Settings → Scripts → Stop all running scripts** cancels
current work. Use Pause to block new runs.

The script VM has no direct file, network, process or timer access. Browser pages have their own network access. Source maps are disabled.
Output conversion skips getters and proxies and limits depth to 16, entries to
4,096, strings to 64 KiB and total size to 256 KiB. Regex searches stop after one second.

## Owner sessions

Use a trusted browser on a separate device. Selecting **Remember this browser**
during pairing (off by default) or signing in directly at `/take` with a passkey
or pairing code grants **30 days** of [Take Control](take-control.md) access. Use does not extend expiry. The server holds up to ten session
hashes. The `droidpod_owner` cookie uses HttpOnly, SameSite=Strict and Secure over TLS.

An invitation or MCP token alone cannot grant viewer access. The active phone viewer
can see the pairing code, change settings and operate protected apps. Android
still controls capture and the lock screen. Agents and webhooks stay blocked until
manual return or, for the phone only, [verified automatic return](take-control.md#return-control).
After five idle minutes, even with the tab closed, automatic return requires a
valid owner session and an unlocked Home screen. Widgets, recent tasks and
notifications may expose private content. Notifications stay private until
the server confirms return.

Agents cannot open the phone’s DroidPod host (`protected_ui`).

## Managed browser

[Browser tasks](tools.md#browser-tasks) belong to one client at a time. All
paired clients share the same site data. **Take control** blocks both targets
and webhooks. Browser turns never return on a timer, even after a disconnect.
**End** (**End task** in the remote viewer) closes tabs but keeps saved sign-ins.

On the phone, **Settings → Managed Browser** controls access for all clients.
Turning off **Let agents use the browser** closes every tab and blocks new tasks.
**Stop** closes all tabs but allows new tasks. Both keep site data.
**Cookies and site data → Clear** also deletes saved sign-ins from this browser.

- **A paired agent has a browser's developer tools.** `page.evaluate` runs JavaScript in a page of the
  managed browser and `page.cdp` calls Chromium's DevTools methods on it. They can read password fields, and
  the cookies of every site you have signed in to there. A script that an agent has left in a page before you
  take control stays in it: it can see what you type during Take Control and pass it on. DroidPod blocks new
  calls while you are in control, but does not find or remove such a script. Revoke All does not end a
  website session whose cookie was copied; sign out on that site for that. Pair only clients you trust with
  the sites you sign in to, and enter passwords in a **New tab** that you open during Take Control: it starts
  without the scripts of the agent's page. If you doubt a client, also clear the site data on the phone.

- The floating preview hides during phone actions, captures, takeover and
  protected windows. The full-screen browser is protected from agent phone input.
  Cefrium can log a download URL locally before cancellation. See the
  [browser contract](../android-app/BROWSER_RPC.md).

## Sensitive App Guard

**The guard is on by default with an empty list.** Under **Home → Protected apps**,
select apps, enter package names (including work profiles) or add prefixes like
`com.example.*`. Uncheck individual exceptions. Upgrades from a built-in list
copy rules, exceptions and switch state once. Only the owner can edit rules
locally or via Take Control. Changes apply immediately to existing notifications too.

- Protected apps block agent launches, interaction, capture and notification access.
  The system UI, launcher and keyboard cannot be protected. Package rules cannot
  identify websites inside a browser.
- DroidPod hides recognized notification text on system screens (`hidden_protected`).
  Visible text blocks screenshots (`blocked_notification`), but a status icon alone
  does not. Custom layouts or a disconnected notification listener can defeat recognition.
- Protected windows, widgets and identified recents previews block capture
  (`blocked_app`). An incomplete screen check returns `screenshot_failed`.

## Display controls

**Keep screen on while controlling** defaults on. Successful inputs renew an
unlocked display hold for up to 30 seconds. Reads and failures do not. Pause,
revocation, screen-off or a protected app ends the agent’s hold. Owner input
can hold the display for 15 seconds in protected apps. System timeout stays unchanged.

**AMOLED black screen** (Android 13+) starts only on the phone under **Settings →
Display → Start**. A dim moving label shows control or standby. Double-tap to
uncover, or press Volume Down twice within 0.4 seconds to uncover and pause
even when the shortcut is off. Screen-off, lock, Pause, revocation, a protected
app or service shutdown ends the session.

**The phone remains unlocked and can still sleep.** Android may show system UI.
A local touch at the exact start of a remote gesture can reach the app.
[Capture support](tools.md#amoled-black-screen) varies by Android version.

## Local data and device access

- **Backups.** Cloud backup and device transfer exclude app data. Set up and
  pair again on a new phone. Recents hides DroidPod’s window. On Android 11–12
  this also prevents local screenshots of DroidPod.
- **Clipboard.** All paired clients, including existing ones, can read and replace clipboard text.
  Writes take no focus and work on DroidPod's main screen. Reads are blocked there.
  Both are blocked over a guarded app or the private browser and while the phone is locked or asleep.
  On Android 10 and later a read briefly moves focus to DroidPod and may dismiss the keyboard.
  Empty or non-text clips return `clipboard_unavailable`. Sensitive clips, Tailscale keys containing `tskey-`, the saved auth key, DroidPod secrets and recognized
  protected notification text return `clipboard_protected`. A clip can outlive its source app. Sensitive
  App Guard cannot identify every clip copied from a protected app after you leave it. Keyboard history
  may retain written text.
- **Paste.** `phone.key("paste")` asks the focused Android field to paste once.
  `page.paste(target?)` inserts one text clip (up to 64 KiB) in the managed browser.
  Both require an awake, unlocked phone and may briefly take focus. By default
  Sensitive App Guard blocks marked clips (`clipboard_protected`), Android password
  fields (`ime_password`) and sensitive web fields (`sensitive_field`), including
  passwords, one-time codes and card details. **Turning the guard off lets every
  paired client paste marked secrets into any allowed destination**, including
  ordinary text fields. Other phone keys still refuse password fields. Direct
  clipboard reads always refuse marked clips. DroidPod secrets and Tailscale keys
  remain blocked. Paste replies and logs omit the clip and its length. The phone
  reply omits the screen. The receiving app or site can read or transmit the value.
  Subsequent screen reads can expose ordinary fields, and page scripts,
  `page.evaluate` and `page.cdp` can observe even password fields.
- **Files.** [Transfers](tools.md#file-transfers)
  require pairing. Clients can read only their own handles and files the
  owner explicitly confirms in Share Inbox (32 files, 64 MiB, 24 hours). Agents
  cannot confirm sharing or browse storage. Transfers check content type, pause
  and revocation. Logs omit IDs, filenames and contents.
- **Passwords and locks.** Agents can type into masked fields but cannot read
  their contents. DroidPod never stores or enters lock credentials. Paired clients
  can [lock the phone or dismiss a lock requiring no credential](tools.md#the-lock-screen).
- **Links.** Only HTTP(S) opens by default. Explicit deep links still exclude
  `intent:`, `file:` and `content:`.

## Updates

DroidPod installs only the [latest official release](setup.md#updating). It checks
the private download against the release checksum, package, release name, higher
version code and installed signer set. Android verifies the signer again. This
depends on the repository’s signing key. Android’s install permission is broad.
DroidPod uses it only for self-updates and you can disable it afterwards.

Paired clients can initiate updates by default and operate Android’s permission
and confirmation screens. Pause, revoke or disable agent updates under **Settings →
Updates** to cancel before installation starts. The separate daily check sends
GitHub the phone’s IP and app identity without model, installed version or device ID.
Disable it to check only on request.

Follow the [private reporting instructions](../SECURITY.md) to report a vulnerability.
