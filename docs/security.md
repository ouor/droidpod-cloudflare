[DroidPod](../README.md) / [Documentation](../README.md#documentation)

# Security and privacy

## Before you pair

- Use a spare phone with only the accounts you want to share. An agent can read
  private messages and follow misleading instructions in apps or notifications.
- Choose [protected apps](#sensitive-app-guard) and review the permissions on
  the consent page. Even read-only access includes screens and notifications.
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
  MCP cannot read the code or operate or capture DroidPod’s screen. The server compares codes in constant time.
  Five wrong attempts lock pairing globally for 30 seconds. Each further failure doubles the
  delay up to 15 minutes, even across restarts. Tap **Unlock** under the code
  just before pairing to reset the count. Regenerating the code leaves paired clients connected.
- **Scopes.** `phone:read` covers screens, apps and notifications. Control tools
  are hidden and return `insufficient_scope`. `phone:control` includes reading.
  Without a scope, authorization codes grant both and Device Flow grants read-only.
  Choose read-only before approval or [request it separately](setup.md#connecting-without-a-localhost-callback).
  Revoke the client first to downgrade existing tokens.
- **Tokens.** The phone stores SHA-256 hashes of tokens and client secrets.
  Access tokens expire after 30 days, refresh tokens after 90 days of inactivity.
  Refresh rotates the token with a 60-second retry window. Clients registered
  with a `client_secret` must supply it at the token endpoint.

## Stop access and review activity

**Pause** blocks MCP (`503 server_paused`), local commands, approvals, token issuance
and refresh until **Resume**, even after reboot. **Revoke All** deletes registrations,
tokens, pending approvals and registered passkeys, and signs out all owner browsers.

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

Only the owner sets [script policy](scripts.md#saved-scripts-and-approvals).
Unsaved policy changes roll back. Script steps obey the same scopes and guards
as tools. Even a nested protection refusal ends a run. **Settings → Scripts →
Stop all running scripts** stops current work. Choose **Off** or pause to block new runs.

Scripts have no file, network, process or timer access. Source maps are disabled.
Output conversion skips getters and proxies and limits depth to 16, entries to
4,096, strings to 64 KiB and total size to 256 KiB. Regex searches stop after one second.

## Owner sessions

Use a trusted browser on a separate device. Selecting **Remember this browser**
during pairing (off by default) or signing in directly at `/take` with a passkey
or pairing code grants **30 days** of [Take Control](take-control.md) and script
approval access. Use does not extend expiry. The server holds up to ten session
hashes. The `droidpod_owner` cookie uses HttpOnly, SameSite=Strict and Secure over TLS.

An invitation or MCP token alone cannot grant viewer access. The active owner
can see the pairing code, change settings and operate protected apps. Android
still controls capture and the lock screen. Agents and webhooks stay blocked until
manual return or [verified automatic return](take-control.md#return-control).
After five idle minutes, even with the tab closed, automatic return requires a
valid owner session and an unlocked Home screen. Widgets, recent tasks and
notifications may expose private content. Notifications stay private until
the server confirms return.

Opening `/approve/<id>` makes no change. Decisions require a session-bound form
and a fresh session check. Pairing lockout applies. Requests expire after five
minutes. Pause and Revoke All close approvals. Agents cannot open the phone’s
DroidPod host (`protected_ui`).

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
- **Clipboard.** Control access allows reading and replacing text. Reads on
  Android 10+ can dismiss the keyboard. Non-text or empty clips return
  `clipboard_unavailable`. Sensitive clips, Tailscale keys (`tskey-`), DroidPod secrets and
  recognized protected notifications return `clipboard_protected`. Copied text
  and keyboard history may outlive the source app and escape its protection.
- **Files.** [Transfers](tools.md#file-transfers-phone_files-post-files-get-filesid)
  require control access. Clients can read only their own handles and files the
  owner explicitly confirms in Share Inbox (32 files, 64 MiB, 24 hours). Agents
  cannot confirm sharing or browse storage. Transfers check content type, pause
  and revocation. Logs omit IDs, filenames and contents.
- **Passwords and locks.** Agents can type into masked fields but cannot read
  their contents. DroidPod never stores or enters lock credentials. Control clients
  can [lock the phone or dismiss a lock requiring no credential](tools.md#the-lock-screen).
- **Links.** Only HTTP(S) opens by default. Explicit deep links still exclude
  `intent:`, `file:` and `content:`.

## Updates

DroidPod installs only the [latest official release](setup.md#updating). It checks
the private download against the release checksum, package, release name, higher
version code and installed signer set. Android verifies the signer again. This
depends on the repository’s signing key. Android’s install permission is broad.
DroidPod uses it only for self-updates and you can disable it afterwards.

Control clients can initiate updates by default and operate Android’s permission
and confirmation screens. Pause, revoke or disable agent updates under **Settings →
Updates** to cancel before installation starts. The separate daily check sends
GitHub the phone’s IP and app identity without model, installed version or device ID.
Disable it to check only on request.

Follow the [private reporting instructions](../SECURITY.md) to report a vulnerability.
