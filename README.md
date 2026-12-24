<p align="center">
  <img src="docs/assets/droidpod-icon.png" width="96" alt="DroidPod app icon">
</p>

<h1 align="center">DroidPod</h1>

<p align="center"><strong>Give your AI agent a real phone.</strong><br>One APK. No PC. No root.</p>

<p align="center">
  <a href="https://github.com/HyunSeob/droidpod/actions/workflows/ci.yml"><img src="https://github.com/HyunSeob/droidpod/actions/workflows/ci.yml/badge.svg" alt="CI"></a>
  <a href="https://github.com/HyunSeob/droidpod/releases"><img src="https://img.shields.io/github/v/release/HyunSeob/droidpod?sort=semver" alt="Release"></a>
  <a href="https://github.com/HyunSeob/droidpod/stargazers"><img src="https://img.shields.io/github/stars/HyunSeob/droidpod" alt="GitHub stars"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue.svg" alt="License: MIT"></a>
  <img src="https://img.shields.io/badge/Android-9%2B%20%C2%B7%20arm64%20%2F%20armeabi--v7a%20%2F%20x86__64-3DDC84" alt="Android 9+ arm64, armeabi-v7a and x86_64">
  <img src="https://img.shields.io/badge/MCP-Streamable%20HTTP%20%2B%20OAuth%202.0-8A2BE2" alt="MCP Streamable HTTP + OAuth 2.0">
</p>

> [!IMPORTANT]
> This fork uses a **Cloudflare Tunnel** instead of Tailscale. Setup, the security trade-off and how to
> merge upstream releases: [docs/cloudflare.md](docs/cloudflare.md).

Turn a spare Android phone into a remote MCP server. Your agent can open native apps,
read the screen and reply to notifications.

<p align="center">
  <a href="https://hyunseob.github.io/droidpod/install.html"><strong>Install &amp; connect</strong></a> ·
  <a href="https://hyunseob.github.io/droidpod/?scene=apps#stage">Explore all three demos</a> ·
  <a href="#documentation">Documentation</a>
</p>

<p align="center">
  <a href="https://hyunseob.github.io/droidpod/?scene=apps#stage"><img src="docs/assets/booking-demo.gif" width="704" alt="Simulated demo of an agent finding a dinner reservation and sharing the time, address and map in a WhatsApp family chat"></a><br>
  <em>Simulated demo · An agent finds a dinner reservation and shares it in a WhatsApp family chat.</em>
</p>

## What can it do?

Try these prompts with a paired agent. The examples depend on the apps and accounts on your phone.

| Ask your agent | What happens on Android |
| --- | --- |
| “What did I miss while I was away?” | The agent reads recent notifications and summarizes them. |
| “Use the Open button on the report download.” | It checks the active notification and [sends the selected button](docs/tools.md#notification-buttons) without opening the shade. |
| “Reply to Mina that I’ll be ten minutes late.” | It uses the notification’s inline reply if the app offers one. |
| “Find tonight’s reservation and send the address to Family.” | It reads the booking, switches to the chat app and sends the details. |
| “Compare the two coupons and show me the total before I order.” | It checks the cart and reports the discounted price. |
| “Which calendar apps are installed?” | It searches the list of launchable apps without opening them. |

For event-driven workflows, a [notification webhook](docs/webhook.md) can forward new alerts
from selected apps to your own endpoint.

## Why DroidPod?

DroidPod runs the MCP server on the phone itself. You can leave the phone on Wi-Fi
and turn off your computer.

| | Desktop agent using ADB over USB | DroidPod |
| --- | --- | --- |
| Where the phone connection runs | On a connected computer | Inside the Android app |
| Setup on the phone | Enable USB debugging and authorize the computer | Grant Accessibility and notification access |
| How the agent connects | Through the computer’s ADB tools | Over HTTPS with MCP and OAuth |
| How to stop access | Disconnect USB or revoke debugging authorization | Tap **Pause** or **Revoke All** |

## Quick start

Use a **spare Android 9+ device (64-bit ARM, 32-bit ARM or `x86_64`)**, a [Tailscale account](https://tailscale.com)
and a client that supports remote MCP over Streamable HTTP with OAuth.

> **Runs on** Samsung, Xiaomi, Motorola and OnePlus devices with Android 10, 13, 15, 16 and 17, as tested by
> the project and its users ([device list](docs/setup.md#tested-on)). DroidPod is still an early release:
> review [what an agent can access](#security-and-privacy) before pairing.

<p align="center">
  <a href="https://hyunseob.github.io/droidpod/install.html"><img src="docs/assets/install-qr.png" width="164" alt="Scan on Android to install DroidPod"></a><br>
  <strong>Scan on Android to install</strong> · <a href="https://github.com/HyunSeob/droidpod/releases/latest">GitHub Releases</a>
</p>

1. **Install the APK.** Scan the QR code or open [Install & connect](https://hyunseob.github.io/droidpod/install.html)
   on the phone. For `x86_64`, choose the `-x86_64.apk` file when you [download the APK and checksums](https://github.com/HyunSeob/droidpod/releases/latest).
2. **Complete the in-app checks.** Allow notifications, Accessibility and notification access,
   then exempt DroidPod from battery optimization. On Android 13+, you may need
   **App info → ⋮ → Allow restricted settings** first.
3. **Sign in to Tailscale.** Enable MagicDNS and HTTPS certificates. For a cloud connector,
   also enable **Public Funnel** in your tailnet policy. If the client runs inside your tailnet,
   choose **Tailnet Only** to keep the endpoint private. Wait for **LIVE**.
4. **Choose protected apps** on the Home tab before pairing. New installs start with an empty list.
   **Pair your agent.** Add the phone’s **MCP URL** to your client as a remote connector.
   Review the requested permissions and enter the six-digit code only on the DroidPod
   consent page at the same HTTPS host as the MCP URL. **Never paste the pairing code into chat.**
5. **Check the connection.** Ask the agent to call `phone_status`. If you granted control,
   unlock the phone and try the following prompt.

> Open Calculator on my phone, calculate 123 × 456 and read back the result.

You should see **56,088**. For Tailscale policy examples, client-specific instructions
and help with blocked callbacks, see the [full setup guide](docs/setup.md).
If a client loses its connection, open [Connection diagnostics](docs/setup.md#connection-diagnostics)
under **Settings → Network** on the phone before restarting the server.

<details>
<summary>Have your agent walk you through setup</summary>

Paste this into a chat that can read [the agent setup guide](docs/agent-setup.md).

```text
Read https://hyunseob.github.io/droidpod/agent-setup.md and guide me through DroidPod setup one step at a time. If there is no MCP connector menu or it fails, do not stop just because that menu is missing: check whether your shell or HTTP tool (such as curl or Python) can send HTTPS requests and save tokens privately in a workspace file (never in chat or logs), and if so use OAuth Device Flow to call MCP directly. I’ll enter the pairing code only on the DroidPod consent page. Verify with phone_status. If phone_status succeeds and you support skills, offer to install the optional DroidPod skill (https://raw.githubusercontent.com/HyunSeob/droidpod/main/SKILL.md) once. Install it only with my explicit consent. If blocked, tell me which step failed and what to try next.
```

</details>

**Already connected?** Install the optional [DroidPod skill](SKILL.md) in your agent’s skills directory as `droidpod/SKILL.md` for screen navigation, inline replies and recovery from interrupted actions.

## Screenshots

<p align="center">
  <img src="docs/screenshots/droidpod-live.png" width="240" alt="DroidPod Home: Live status banner, Pause control, 6-digit pairing code, Device and Tailnet labels, MCP URL, prompt buttons, connected clients, Sensitive App Guard and Control indicator">
  &nbsp;&nbsp;
  <img src="docs/screenshots/droidpod-settings.png" width="240" alt="DroidPod Settings: Public Funnel vs Tailnet Only switch, Tailscale hostname, and Notification webhook configuration">
  &nbsp;&nbsp;
  <img src="docs/screenshots/oauth-consent.png" width="240" alt="Browser OAuth consent page asking for the 6-digit pairing code">
</p>

## How it works

```text
Remote MCP client
       │  HTTPS · OAuth 2.0
       ▼
Public Funnel or Tailnet Only
       │
       ▼
Android phone
  ├── Embedded Go server     Tailscale, TLS, OAuth and MCP
  └── Android services       Screen reading, taps, typing and notifications
```

TLS terminates on the phone. The embedded server passes requests to Android over an
authenticated, encrypted local connection. The agent normally reads a compact text tree
and can request a screenshot when it needs visual context.

[See the architecture and build instructions](docs/development.md)

## Take Control

When a task needs your input, ask the agent for a Take Control link or open
`/take` on your phone’s DroidPod HTTPS host. Sign in on a personal browser,
check the requesting client and take over the actual Android screen. You can
tap, swipe, enter text and explicitly return control. The signed-in owner can
also operate DroidPod and apps protected from agents. Android’s lock screen
and capture restrictions still apply. Closing the tab keeps agents blocked.
[Set up a passkey and learn how to reconnect](docs/setup.md#take-control).

## Security and privacy

- **Use a dedicated phone.** An agent with control access can read messages, operate apps
  and send replies. Keep only accounts you are willing to share with the agent on that device.
  Text in apps and notifications can also mislead an agent.
- **Check the consent page.** Read-only access includes screens and notifications.
  Control access also allows actions such as tapping, typing and sending messages.
- **Choose who can connect.** Public Funnel is the default and exposes the endpoint to the
  internet. Tailnet Only limits connections to your tailnet. Both require OAuth for MCP access.
- **Keep screen on while controlling** is on by default in **Settings**. Each control action can
  hold an already unlocked display on for up to 30 seconds. Only a successful input renews
  the timer; reads and failed inputs do not. **Pause**, revoking access, screen-off, or a
  protected app appearing in any window releases an agent’s hold. Owner inputs
  can hold the display for up to 15 seconds in protected apps too. This does not unlock the phone
  or change the system timeout.
- **AMOLED black screen** (Android 13+). Tap **Start** in **Settings → Display** to put
  DroidPod in the background and cover the display in black. A dim, moving label shows
  who has control or that the phone is on standby. Double-tap to uncover the display
  without pausing. Press Volume Down twice within 0.4 seconds to uncover it and pause
  remote access. This shortcut is enabled for the session even if the Home switch is off.
  The screen can still sleep. Screen-off, locking, Pause, revocation, a protected app or
  service shutdown ends the session. Only the owner can start another one.
  The phone remains unlocked. Android can still show system UI, and a touch
  at the exact start point of a remote gesture can reach the app during that gesture.
  [Screenshot availability](docs/tools.md#amoled-black-screen) depends on the Android version.
- **Stop access from the phone.** **Pause** blocks requests across restarts.
  **Revoke All** removes paired clients, invalidates their tokens, signs out owner browsers and removes registered passkeys from DroidPod.
- **See what agents did.** **Recent activity** on the Home tab lists tool calls, results and access
  changes, without screen content, typed text, app names or links. The record stays on the phone.
- **Choose what to protect.** Sensitive App Guard is on by default and covers only your rules under
  **Home → Protected apps**. Upgrading from a version with a built-in list copies the old rules into
  your settings once, preserving your exceptions. The guard cannot identify a banking website in a browser.
- **Optional hardware pause.** On Home, under **Access & Protection**, turn on **Volume Down pause**
  and press Volume Down twice within 0.4 seconds. Check for the pause notice before relying on it.
  Volume still changes. Repeating the shortcut never resumes access; use **Resume** in DroidPod.
  Pausing blocks further input, but cannot undo an action already sent to Android.
  The shortcut is off by default. DroidPod declares its ability to request key events, so older
  Android versions may warn about observing keys even when the shortcut is off. DroidPod only
  requests events while this setting or AMOLED black screen is active, ignores other keys
  and never consumes them. Delivery with the screen off is not guaranteed. Test it on your
  device and keep the on-screen **Pause** as a fallback.
- **Webhooks are optional.** Enabling one sends notification content to the destination you configure.
- **Updates come from GitHub Releases.** DroidPod checks for a new version once a day and installs it
  from the app, or when an agent with control access asks for it. It accepts only a newer DroidPod
  signed with the same key. Both the check and updates by agents can be switched off in **Settings → Updates**.

## Documentation

| Guide | Contents |
| --- | --- |
| [Setup and troubleshooting](docs/setup.md) | Permissions, Tailscale policy, client setup, Device Flow and updates |
| [MCP tools](docs/tools.md) | All 26 tools, selectors, list reading, scripts, screen trees, action results and safety checks |
| [Notification webhook](docs/webhook.md) | App filters, payloads and signature verification |
| [Security and privacy](docs/security.md) | OAuth scopes, pairing, token lifetime and data protection |
| [Development](docs/development.md) | Architecture, tests, APK builds, signing and releases |
| [Agent setup guide](docs/agent-setup.md) | Walk a user through pairing and verify the connection |
| [DroidPod skill](SKILL.md) | Operate a connected phone, verify results and recover from errors |

## Known limitations

- On Android 10 and older, screenshots use MediaProjection: enable them once in the DroidPod app (Enable screenshots); a remote client cannot trigger the consent dialog, and pausing or revoking access turns screenshots off again.
- DroidPod cannot enter your PIN, pattern or password. It opens only a lock screen that needs none.
  Waking the display depends on the device.
- Android 12 and 14 have no device reports yet. Android 9 and 11 have only been tried on emulators.
- Some manufacturers restrict background services even after battery optimization is disabled.
- Webhook deliveries are not retried.

See [tested devices](docs/setup.md#tested-on) and [other limitations](docs/setup.md#known-limitations).

## Contributing

Reports from other phones are especially useful. [Open an issue](https://github.com/HyunSeob/droidpod/issues)
with the device model, Android version, network mode and steps to reproduce the problem.
Remove pairing codes, tokens and private notification content before sharing logs or screenshots.

Translations of the Android app UI, OAuth consent pages, and website are also welcome — see [TRANSLATING.md](TRANSLATING.md).

Please report vulnerabilities through a private GitHub security advisory, as described in [SECURITY.md](SECURITY.md).

MCP Registry: `io.github.HyunSeob/droidpod`

[![HyunSeob/droidpod MCP server](https://glama.ai/mcp/servers/HyunSeob/droidpod/badges/score.svg)](https://glama.ai/mcp/servers/HyunSeob/droidpod)

## Star History

<a href="https://trendshift.io/repositories/412730?utm_source=trendshift-badge&amp;utm_medium=badge&amp;utm_campaign=badge-trendshift-412730" target="_blank" rel="noopener noreferrer">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://trendshift.io/api/badge/trendshift/repositories/412730/daily?language=Java&amp;theme=dark">
    <img src="https://trendshift.io/api/badge/trendshift/repositories/412730/daily?language=Java" alt="HyunSeob/droidpod | Trendshift" width="250" height="55">
  </picture>
</a>

<a href="https://www.star-history.com/#HyunSeob/droidpod&amp;Date">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/svg?repos=HyunSeob/droidpod&amp;type=Date&amp;theme=dark">
    <img src="https://api.star-history.com/svg?repos=HyunSeob/droidpod&amp;type=Date" alt="DroidPod GitHub stars over time">
  </picture>
</a>

## License

[MIT](LICENSE) © 2026 HyunSeob

DroidPod embeds [Tailscale](https://github.com/tailscale/tailscale) (BSD-3-Clause). It is not affiliated
with or endorsed by Tailscale Inc., Anthropic, OpenAI, Meta, xAI or Kakao. Product names mentioned in this
repository are trademarks of their respective owners.
