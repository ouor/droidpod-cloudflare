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
> This fork uses a **Cloudflare Tunnel** instead of Tailscale. Setup and the security trade-off:
> [docs/cloudflare.md](docs/cloudflare.md). New upstream releases: [docs/upstream-updates.md](docs/upstream-updates.md).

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
| “Check my latest order on the shop's site.” | Opens it in the managed browser and asks you to take control if sign-in is needed. |
| “Which calendar apps are installed?” | It searches the list of launchable apps without opening them. |

For event-driven workflows, a [notification webhook](docs/webhook.md) can forward new alerts
from selected apps to your own endpoint.

For web tasks on Android 10+, the [managed browser](docs/tools.md#browser-tasks)
can keep working off screen. Agents use checked TypeScript through `run`.
Use `help` for the current phone and browser APIs.

## Why DroidPod?

The phone runs its own server. No USB debugging or computer needs to stay on.
Use Public Funnel for cloud connectors or Tailnet Only for private access.

## Quick start

Use a **spare Android 9+ device (64-bit ARM, 32-bit ARM or `x86_64`)**, a [Tailscale account](https://tailscale.com)
and a client that supports remote MCP over Streamable HTTP with OAuth.
The APK is about 200 MB. Use Wi-Fi and keep at least 500 MB free.

> Review [what an agent can access](#security-and-privacy) before pairing.
> Check [device compatibility](docs/troubleshooting.md#device-compatibility) if you use a custom ROM or an older phone.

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
   choose **Tailnet Only** to keep the endpoint private. Wait for **Live**.
4. **Choose protected apps** on the Home tab before pairing. New installs start with an empty list.
   **Pair your agent.** Add the phone’s **MCP URL** to your client as a remote connector.
   Review full access to the phone and shared browser and enter the six-digit code only on the DroidPod
   consent page at the same HTTPS host as the MCP URL. **Never paste the pairing code into chat.**
5. **Check the connection.** Ask the agent to call `status`. Unlock the phone and try the following prompt.

> Open Calculator on my phone, calculate 123 × 456 and read back the result.

You should see **56,088**. For Tailscale policy examples, client-specific instructions
and help with blocked callbacks, see the [full setup guide](docs/setup.md).
If a client loses its connection, open [Connection diagnostics](docs/troubleshooting.md#connection-diagnostics)
under **Settings → Network** on the phone before restarting the server.

<details>
<summary>Have your agent walk you through setup</summary>

Paste this into your agent:

```text
Use https://hyunseob.github.io/droidpod/agent-setup.md as a reference to guide me through setting up DroidPod on my own Android device one step at a time. Use a built-in remote MCP connector if available; otherwise, if your environment allows outbound HTTPS requests and private local token storage, use standard OAuth 2.0 Device Flow. I’ll verify the HTTPS origin and enter the pairing code only on the DroidPod consent page. Verify with status. If a step is not permitted or fails, stop and tell me which step failed and what to try next.
```

</details>

**Already connected?** The optional [DroidPod skill](SKILL.md) covers checked TypeScript
for the Android phone and managed browser, owner handoff and recovery after interruptions.
Install it as `droidpod/SKILL.md` in your agent’s skills directory, replacing any 0.x copy.
For local guides, copy [references/](references/) to `droidpod/references/`.
The skill also works on its own with on-demand guides.

## Screenshots

<p align="center">
  <img src="docs/screenshots/droidpod-live.png" width="240" alt="DroidPod Home: Live status banner, Pause control, 6-digit pairing code, Device and Tailnet labels, MCP URL, prompt buttons, connected clients, Sensitive App Guard and Control indicator">
  &nbsp;&nbsp;
  <img src="docs/screenshots/droidpod-settings.png" width="240" alt="DroidPod Settings: Public Funnel vs Tailnet Only switch, Tailscale hostname, and Notification webhook configuration">
  &nbsp;&nbsp;
  <img src="docs/screenshots/oauth-consent.png" width="240" alt="Browser OAuth consent page asking for the 6-digit pairing code">
</p>

## How it works

The [embedded server](docs/development.md#architecture) terminates HTTPS on the phone
and talks to Android services over an encrypted local connection. Agents can read
the screen as text or request a screenshot.

## Take Control

Use [Take Control](docs/take-control.md) from a trusted browser to finish a manual step.
After five minutes without input, DroidPod tries to return the **phone** to Home
and restore agent access, even if you close the tab. Android must confirm Home.

For a **managed browser** task, tap the floating preview to watch, then **Take control**
to interact. The phone can stay asleep during a remote browser handoff. Closing
the viewer keeps the task private until you return control or end it.
[Open a new tab](docs/take-control.md#take-over-the-managed-browser) for passwords or codes.
Scripts left in an existing tab can observe what you type.

## Security and privacy

- **Review clients before upgrading.** Every paired token, including a previously
  read-only token, gains full access to the phone and signed-in browser sites.
  Revoke clients you no longer trust before upgrading.
- Use a spare phone. A client can send messages, use notification buttons and
  start updates. On-screen text can mislead an agent.
- Public Funnel exposes the endpoint to the internet. Both modes require OAuth.
  The [app guard](docs/security.md#sensitive-app-guard) cannot identify websites inside a browser.
- **Pause** persists across restarts. **Revoke All** disconnects clients, signs out owner
  browsers and removes passkeys. Review calls under **Recent activity** on Home.

## Documentation

| I want to… | Guide |
| --- | --- |
| Install, pair a client or update the app | [Setup](docs/setup.md) |
| Fix pairing, connection or device issues | [Troubleshooting](docs/troubleshooting.md) |
| Take over the phone or managed browser | [Take Control](docs/take-control.md) |
| Control what agents can see and do | [Security and privacy](docs/security.md) |
| Look up tools, selectors and results | [MCP tools](docs/tools.md) |
| Automate several steps in one call | [Scripts](docs/scripts.md) |
| Fix a rejected call after an update | [Input migration](docs/tools.md#fix-rejected-calls) |
| Forward notifications to a server | [Webhook](docs/webhook.md) |
| Guide a user through pairing or use a connected phone | [Agent setup](docs/agent-setup.md) · [DroidPod skill](SKILL.md) |
| Build, test or document DroidPod | [Development](docs/development.md) · [Documentation guidelines](DOCUMENTATION.md) |

## Known limitations

DroidPod cannot enter a PIN, pattern or password. Wake and screenshot support
[vary by device](docs/troubleshooting.md#device-compatibility).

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

The managed browser uses Cefrium (LGPL-3.0-or-later), which includes CEF and Chromium.
See [third-party notices](android-app/assets/THIRD_PARTY_NOTICES.md).

DroidPod embeds [Tailscale](https://github.com/tailscale/tailscale) (BSD-3-Clause). It is not affiliated
with or endorsed by Tailscale Inc., Anthropic, OpenAI, Meta, xAI or Kakao. Product names mentioned in this
repository are trademarks of their respective owners.
