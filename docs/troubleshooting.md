[DroidPod](../README.md) / [Documentation](../README.md#documentation)

# Troubleshooting

| Symptom | Start here |
| --- | --- |
| Cannot pair or grant permissions | [Setup and pairing](#if-setup-stalls) |
| Notifications work but screen actions fail | [Accessibility disconnects](#accessibility-disconnects) |
| Client cannot reach the phone | [Connection diagnostics](#connection-diagnostics) |
| Repeated calls are slow | [TLS delays](#diagnosing-tls-delays) |
| Phone sleeps or stays locked | [Device compatibility](#device-compatibility) |
| Screenshots stop working after Pause or Revoke | [Screenshot consent](#screenshot-consent) |
| Browser unavailable | Check [`status.browser.reason`](tools.md#browser-tasks). The browser requires Android 10+ and **Settings → Managed Browser → Let agents use the browser**. |
| Floating preview missing | On Android 10+, enable **Settings → Managed Browser → Floating browser preview**, connect Accessibility and keep the screen on and unlocked. Close protected apps and turn off Black screen. The [preview](take-control.md#watch-or-browse-on-the-phone) hides during phone actions, captures and Take Control. If you tapped **×**, it stays hidden for this task. |
| Agent access stays blocked after a handoff | [Reconnect or end Take Control](take-control.md#reconnect-or-end-a-session) |

## If setup stalls

- **“This client is not registered with DroidPod.”** Check the current MCP URL,
  including any hostname suffix. Remove and re-add the connector to register again.
  Registration is checked before the code. If needed report client and app versions
  and exact error text. Omit the consent URL, pairing code and tokens.
- **“Could not pick an IPv6 address: no IP available.”** If the phone is missing
  from Tailscale’s admin console, retry sign-in first. If the error persists,
  remove only this phone’s DroidPod node if listed, to avoid a `-1` hostname suffix.
  In DroidPod, use **Settings → Network → Tailscale node → Reset** and sign in again.
  Reset clears local sign-in, the saved auth key and cached certificates. It keeps
  permissions, clients, scripts and activity. Avoid Android’s **Clear storage**,
  which also revokes Accessibility and notification access.
- **Paired but missing access.** Pairing grants no Android permissions.
  **Continue without all permissions** skips checks once Tailscale is live.
  Review Home or **Settings → System checks**. Grant **Notifications** and
  **Notification access** separately, then retry `status`.
- **Agent refuses to follow the online setup guide.** Some clients run strict
  safety checks on external web pages and decline instructions fetched from a URL.
  Start a new chat and paste **Copy setup prompt** from DroidPod (or the
  [install page](https://hyunseob.github.io/droidpod/install.html)), which connects
  directly to your device’s MCP URL using standard OAuth 2.0 without fetching an
  external guide, or add the MCP URL in your client’s remote MCP connector settings.

## Accessibility disconnects

If replies work but screen controls fail, check [diagnostics](#connection-diagnostics)
before restarting. Compare the switch with the live connection. An unbind can leave
the app running. Compare UTC connection, unbind and destruction times with **Last
app exit**, which may predate the incident.

With notifications allowed and the switch on, the running bridge alerts after
15 seconds disconnected. If it persists, toggle DroidPod off and on in Accessibility
settings. On OxygenOS, [opening the intended clone manually](https://github.com/HyunSeob/droidpod/issues/91)
may help. Confirm reconnection before resuming.

## Connection diagnostics

Before restarting, open **Settings → Network → Connection diagnostics** on the phone.
Retry `status` from the affected client. After a few seconds compare UTC times.
A dash means no observation.

- **Local control** tracks sync with the server. **RPC listening** and **Last RPC**
  cover server-to-Android traffic including file transfers. An open port alone
  cannot confirm communication or identify its owner.
- **Listener ready** confirms local startup. **Online** requires a running backend,
  online node and valid key. Compare accepted connections, TLS and HTTP counts for
  this server run. Check the date and mode on saved samples after control-link loss.
- **Last MCP request** includes rejections and other clients. Reused connections
  need no new handshake. Unchanged times may mean the attempt never reached the phone.
- **Check Public Funnel** tests only this phone’s route to its anonymous `/health`
  (15 seconds, no redirects, no MCP). It looks up the Funnel hostname and requests
  `/health` once through each public address, up to 16 across IPv4 and IPv6. Each
  request that arrives increments connection and TLS counts but not **Last HTTP**.
  TCP and TLS times are cumulative, from the fastest endpoint that got furthest.
  Blank stages did not complete. Local DNS or routing can differ from the client’s.
  See [how to read the result](#partial-funnel-outages).

**Copy diagnostics** puts versions, API level, times, counts and status on the
clipboard as sensitive data. Review before sharing. It excludes addresses, IDs,
credentials, content and raw logs. No automatic upload or MCP access.
The latest sample and 24 events survive updates. Android 11+ may report an
exit time and reason. Abrupt exits can leave gaps.

### Partial Funnel outages

A `*.ts.net` name resolves to several Tailscale ingress servers. If some of them
fail, clients connect or time out depending on the address they pick. The check
reports each IP family separately, with counts by the stage that failed.

| Result | Meaning |
| --- | --- |
| **HTTPS responded on this phone** | Every ingress endpoint this network can reach answered. |
| **Partial Funnel outage** | The phone answered through at least one endpoint, so its server, certificate and Funnel setup work. The others failed on the way. Check [Tailscale status](https://status.tailscale.com) and retry. Restarting, resetting the node or pairing again does not repair an ingress server. |
| **TCP connection failed**, **TLS handshake failed** or **Missing or unexpected HTTP response** | No endpoint answered. The label names the furthest stage any of them reached. The cause can be this phone, its network or Funnel. Check **Listener ready** and Tailscale **Online** first. |
| **DNS lookup failed** | No address was found, so no endpoint was tried. |

**Not counted as an outage** means that no endpoint of that IP family accepted TCP
while the other family’s did. Networks with only IPv4 or only IPv6 look like this.
The check cannot tell this apart from an outage of the whole family, so if the
network does support both, try again from another one.

While a partial outage lasts, clients that try another address after a timeout can
still connect. If the client runs inside your tailnet,
[Tailnet Only](setup.md#network-mode-public-funnel-or-tailnet-only) does not use Funnel ingress.

### Automatic reconnection

DroidPod refreshes the Tailscale connection when Android reports a network
return, even if the phone keeps the same IP address. It retries a failed or
deferred refresh up to three times using the latest network state.

In **Public Funnel** mode, a paired phone checks its own anonymous `/health`
over a fresh connection after five minutes without HTTP requests. These checks
can use mobile data. They require a validated network and an online Tailscale
node. DroidPod skips them during Pause, Take Control and active requests.
If the first handshake times out or drops, DroidPod checks all public
endpoints 30 seconds later on the same network. It refreshes the connection
only if every endpoint that accepted TCP also timed out or dropped the
handshake. Partial outages and certificate errors do not trigger recovery.
If the refresh fails, DroidPod checks again after 30 seconds and retries once
if the problem persists. A successful refresh delays the next automatic check
by 30 minutes. This does not restart the server or reset pairing.
Android sleep can delay checks.
Like a manual check, a successful result only covers the route from this phone.

## Diagnosing TLS delays

Reuse one HTTP client and connection pool across calls. Both modes support
HTTP/1.1 keep-alive and HTTP/2, which can share a connection with an active stream.
With Android debugging available, reproduce the delay and share only the numeric
30-second summary for active intervals.

```sh
adb logcat -s DroidPod:I | grep -F '[Transport] tls_ok='
```

- `reused / (http1 + http2)` estimates reuse across clients and routes.
- `tls_ok` includes `resumed` handshakes. `tls_avg_ms` and `tls_max_ms` measure
  successful handshakes from acceptance. `failed` includes reported `timeout`
  errors. `failed_max_ms` covers failed attempts.
- `hello_max_ms` (time to ClientHello) and `cert_max_ms` (certificate lookup)
  can describe different connections. Compare client timings for delays before acceptance.

## Device compatibility

The project has tested setup, screen control, both network modes and webhooks on a POCO X3 Pro
running Android 17 (crDroid). In-app updates have also been tested on Android 9, 11 and 16 emulators.

Users have reported running DroidPod on Samsung, Xiaomi, Motorola and OnePlus devices across
Android 10, 13, 15, 16 and 17, including a 32-bit phone and custom ROMs. These reports cover
individual tasks. They do not establish that every feature works on a given model.

- **Battery managers.** MIUI / HyperOS, One UI, ColorOS and others kill background apps far more
  aggressively than AOSP. Besides the in-app battery step you may need the vendor's own switches
  (autostart, "no restrictions", locking the app in recents). [dontkillmyapp.com](https://dontkillmyapp.com)
  lists them per manufacturer.
- **Waking the screen.** If the device blocks a background wake request (`wake_failed`), wake it locally.
- **Opening a lock screen that needs no PIN.** MIUI / HyperOS and others can keep apps from showing over the
  lock screen. DroidPod then swipes up instead, unless something covers the lock screen (a call, an alarm)
  or a protected app was in use when the phone locked. If neither works, the tools answer `device_locked`.
- **CPU architectures.** Use the [matching APK](setup.md#1-install-the-apk) for the Android system image.
  There is no 32-bit x86 build.
- **Older Android.** The minimum is Android 9. Most [special keys](tools.md#keyboard-input)
  require Android 13. On Android 9 and 10, [text entry](tools.md#safety-behaviors) and
  submission are separate steps.
- **Empty screen tree.** Some apps expose few accessible controls. Try a screenshot if the owner
  permits it and Android allows capture.

### Screenshot consent

On Android 9 and 10, pausing DroidPod, revoking even one client’s access or restarting
the app ends screen capture. Resuming access does not restore it. On the phone, tap
**Enable screenshots** in DroidPod and approve Android’s prompt. A remote client cannot
grant consent. Check that `status.screenshot_consent` reads `granted`.

## Known limitations

- The managed browser needs Android 10+. Check `status.browser.available` and
  **Settings → Managed Browser**. A sleeping tab may reload without unsaved
  edits. [End a disconnected browser task](take-control.md#take-over-the-managed-browser)
  before starting a new one.

- A field whose input type is `VISIBLE_PASSWORD` is masked too, which also hides a few non-secret fields
  that use it to disable autocorrect.
- Recent activity records calls that reached the MCP handler. Requests refused before that (while paused, or
  with an invalid token) are not listed.
- `last_actions`, `operation_id` results and the 60 s duplicate guard live in memory and reset when the app
  process restarts.
- Client registration is open (as dynamic registration requires). At most 50 registrations that never
  completed pairing are kept; beyond that the oldest are dropped, so a client that registered long ago
  without pairing may have to register again. Paired clients are never dropped, and only they count as
  connected.
- Webhook deliveries are not retried, and the last-delivery status line is not kept across app restarts.
- Review [Sensitive App Guard](security.md#sensitive-app-guard) for work profiles and browser limitations.
  You must configure protection again after moving to another phone or clearing app storage.
