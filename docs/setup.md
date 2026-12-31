[DroidPod](../README.md) / [Documentation](../README.md#documentation)

# Set up DroidPod

## Quick start

You need an Android 9+ device (`arm64-v8a`, `armeabi-v7a` or `x86_64`)
and a free [Tailscale](https://tailscale.com) account.
A spare phone is strongly recommended; see [Security and privacy](security.md).

### 1. Install the APK

The APK is about 200 MB. Use Wi-Fi and keep at least 500 MB free.

Choose the APK for your Android system from the [latest release](https://github.com/HyunSeob/droidpod/releases/latest).
Only the latest release receives security fixes.

- 64-bit ARM (`arm64-v8a`, most phones) — `droidpod-<version>.apk`
- 32-bit ARM (`armeabi-v7a`) — `droidpod-<version>-armeabi-v7a.apk`
- 64-bit x86 (`x86_64`, including Android emulators) — `droidpod-<version>-x86_64.apk`

Check the file against `SHA256SUMS.txt` before installing it, or [build it yourself](development.md#build-from-source).
Android will ask you to allow installs from your browser or file manager.

### 2. Allow restricted settings (Android 13+)

Android blocks Accessibility and Notification access for apps installed outside the Play Store until you
lift the restriction by hand:

1. Open DroidPod and tap **Open App Info** in the setup prompt (or long-press the app icon → **App info**).
2. Open the **⋮** menu in the top right and choose **Allow restricted settings**, then confirm with your PIN.

If the menu entry is missing, try to switch on DroidPod under Accessibility once, dismiss the
"Restricted setting" dialog, and look again. The entry only appears after Android has blocked you once.

### 3. Grant the permissions

The first-run setup flow walks through five checks one step at a time and moves to **Home** automatically once all five are ready (re-accessible anytime under **Settings → System checks**):

| Step | Why DroidPod needs it |
| --- | --- |
| **Notifications** | Shows the status notification that keeps the server alive |
| **Accessibility service** | Reads the screen and performs taps, typing and scrolling |
| **Notification access** | Reads notifications and sends inline replies |
| **Battery optimization** | Stops Android from freezing the server in the background |
| **Tailscale & Funnel** | Puts the phone online (next step). Reads **Tailscale (Tailnet only)** in that mode |

### 4. Sign in to Tailscale and enable Funnel (once per tailnet)

If all clients run inside your tailnet, choose **Settings → Network → Tailnet Only**
and skip step 3 below. Tap **Open Tailscale Login** to add the phone to your tailnet.
In the [Tailscale admin console](https://login.tailscale.com/admin):

1. **DNS → MagicDNS:** enable it.
2. **DNS → HTTPS Certificates:** enable them.
3. **Public Funnel only.** In **Access controls**, add the Funnel attribute to the existing policy.
   This example covers all members. Merge the rule into the existing `nodeAttrs` list and
   restrict the target as appropriate. Keep your other policy rules intact.

   ```json
   {
     "nodeAttrs": [
       { "target": ["autogroup:member"], "attr": ["funnel"] }
     ]
   }
   ```

If setup stalls, tap **Configure** on the Home banner or use the setup checklist:

| [Network mode](#network-mode-public-funnel-or-tailnet-only) | Home banner | Checklist button |
| --- | --- | --- |
| Public Funnel | Funnel setup required | **Open Funnel Settings** |
| Tailnet Only | HTTPS setup required | **Open DNS Settings** |

Wait for **Live** and the MCP URL. The first certificate can take a minute.

### 5. Connect a client

Before pairing, open **Home → Protected apps** and select any apps the agent should never access.
New installs start with an empty list. Review the [guard rules](security.md#sensitive-app-guard)
after upgrading or moving to another phone.

On your computer, open [Connect your agent](https://hyunseob.github.io/droidpod/install.html#connect).
Once Live, read **Device** and **Tailnet** under **MCP URL** on your phone. Match both names on
the page, including suffixes like `-1`. The browser builds the URL locally. Check it against the
phone, then choose **Copy setup prompt** for chat or **Copy URL** for connector settings.
If your agent is on the same phone, you can copy the prompt directly from DroidPod.
Keep the pairing code out of chat. If the client cannot register servers in chat or the button
is unavailable, add the **MCP URL** from the app as a remote MCP server (often called a *custom connector*):

- **Claude** (claude.ai, desktop, mobile): Settings → Connectors → *Add custom connector*, paste the URL.
- **Claude Code:** `claude mcp add --transport http droidpod https://droidpod.<your-tailnet>.ts.net/mcp`
- **ChatGPT:** enable developer mode under Settings → Apps & Connectors, then create a connector with the URL.
- **Meta Muse and other clients:** anywhere that accepts a remote (Streamable HTTP) MCP server with OAuth.

Menu names move around between app versions; look for "connector" or "remote MCP server".

**Pair only trusted clients.** The single `droidpod` grant covers every tool on
the phone and in the shared managed browser, including signed-in sites.
The agent must enforce your instructions about when to act.

The client opens DroidPod's consent page in your browser. Type the **6-digit pairing code** shown in the
app only after checking the HTTPS host and requested permissions. Tap **Approve and connect**.
No separate DroidPod account or password is needed.

#### Connecting without a localhost callback

Some clients (such as Pickle) have no custom MCP connector menu, or an agent’s external-document
safety filter may decline to follow the online setup guide. In either case, start a new chat and
paste the self-contained **Copy setup prompt** from DroidPod (or from the
[install page](https://hyunseob.github.io/droidpod/install.html)), which includes your device’s MCP
URL and the standard OAuth 2.0 Device Flow steps without fetching an external webpage. If the
client’s environment allows outbound HTTPS requests (`curl` or Python) and private local token
storage (a workspace file never printed to chat or logs), it can register and pair directly over
RFC 8628. A Client ID comes from OAuth registration; never enter the phone’s pairing code in a
Client ID or secret field.

If Dots, Pickle or another agent shows a blocked localhost page, ask it to call `status` first.
If that works, keep the connection. Otherwise, an agent that can make authenticated HTTP requests
and retain credentials can follow the [Device Flow instructions](agent-setup.md#device-flow-for-direct-http-clients-rfc-8628).
A built-in connector must implement this grant to use it.

Open the verification link on the same HTTPS host as the phone’s MCP URL. Match the request code
(e.g. `ABCD-EFGH-JKLM`) against the one your agent shows. Decline unexpected requests.

Both pairing methods grant full access. An omitted or older scope does not
restrict what the paired client can do. Decline if you need read-only access.

Enter the phone code only on the verified page. After approval, return to the agent.
It checks for a token every five seconds for up to ten minutes. No local callback is needed.

### 6. Verify the connection

After pairing, tap **Copy first prompt** and paste it into the paired agent. It asks the agent
to call `status` and suggest three tasks. Once connected, the server itself exposes workflow
documentation through `help` and `droidpod://guide`. You can also install the optional
[DroidPod skill](../SKILL.md) separately if your agent supports local skill files; it covers
checked TypeScript on the Android phone and managed browser, owner handoff and recovery after
interrupted actions. You can skip the local skill and still use DroidPod.

If you installed a 0.x skill, replace the agent’s local `droidpod/SKILL.md` with the current
1.0 file. Updating the APK leaves that copy unchanged. For a directory installation,
copy [references/](../references/) alongside the file as `droidpod/references/`. With only
the root file, the agent can [request individual guides](tools.md#workflow-guides).

The agent can wake the display on supported
devices and open a lock screen that needs no PIN, but you must enter a PIN, pattern or password
yourself. Unlock the phone and ask
*"Open Calculator on my phone, calculate 123 × 456 and read back the result."* Expect **56,088**.

## Next steps

- <a id="take-control"></a>[Take Control](take-control.md) to finish a step yourself on the phone or in a personal browser.
- [Watch the floating browser preview](take-control.md#watch-or-browse-on-the-phone) or browse privately. The managed browser requires Android 10 or later.
- <a id="if-setup-stalls"></a>[Fix setup or pairing problems](troubleshooting.md#if-setup-stalls).
- <a id="connection-diagnostics"></a>For a lost connection, check [connection diagnostics](troubleshooting.md#connection-diagnostics)
  before restarting. See also <a id="accessibility-disconnects"></a>[Accessibility disconnects](troubleshooting.md#accessibility-disconnects)
  and <a id="diagnosing-tls-delays"></a>[TLS delays](troubleshooting.md#diagnosing-tls-delays).
- <a id="tested-on"></a>Check [device compatibility](troubleshooting.md#device-compatibility)
  and <a id="known-limitations"></a>[known limitations](troubleshooting.md#known-limitations).

## Network mode: Public Funnel or Tailnet Only

The **Settings → Network** card in the app has a two-way switch. Both modes serve the same MCP URL with the same
Let's Encrypt certificate, provisioned on the phone; they differ in who can open a connection to it.

| | **Public Funnel** (default) | **Tailnet Only** |
| --- | --- | --- |
| Reachable from | The whole internet, through Tailscale Funnel | Only devices signed in to your tailnet |
| Pick it for | Cloud-hosted clients: Claude, ChatGPT and Meta Muse connectors call the phone from their own servers | Clients that run on your own machines: Claude Code, Cursor, scripts, a home server |
| Tailscale setup | MagicDNS, HTTPS certificates and the `funnel` node attribute | MagicDNS and HTTPS certificates. No Funnel policy needed |
| Exposure | Hostname is public; OAuth and the pairing code are what protect it | No public listener at all. OAuth and the pairing code still apply inside the tailnet |

Switching saves the choice and restarts the embedded server, which takes a few seconds; connected clients
keep their tokens. In Tailnet Only mode DroidPod opens no Funnel listener and clears any Funnel setting left
on its node, so the public side is closed, not merely unused. A cloud connector cannot reach a phone in
Tailnet Only mode: it is not a device of your tailnet.

The hostname still appears in public Certificate Transparency logs in both modes, because the certificate
is a public one.

## Updating

**Review clients before upgrading to 1.0.** Every existing token gains full access
on upgrade, including tokens that used to be read-only. Revoke untrusted clients
first. Both pairing methods grant every tool on the phone and in the shared
browser, including signed-in sites. The requested OAuth scope does not limit access.
Choose a client that follows your instructions about when to act.

DroidPod looks for a new release on GitHub once a day. When there is one, a notification and a card on
**Home** say so, and **Settings → Updates** has a **Check now** button.

1. Tap **Update**. The first time, Android has to let DroidPod install apps: tap **Open Settings**, switch on
   **Allow from this source**, go back and tap **Update** again. On Android 11 DroidPod restarts when you
   flip that switch, and is back a few seconds later.
2. DroidPod downloads the release, checks it and installs it. Android 9 to 11 ask you to confirm; newer
   versions normally do not.
3. DroidPod restarts by itself and a notification names the new version. Paired clients, settings, the
   Tailscale sign-in and Android permissions stay; connected agents drop for about a minute.
   On Android 10 and older, tap **Enable screenshots** again: Android ends that consent whenever the app
   restarts.

A paired agent hears about the new version too and can install it with
[`update`](tools.md#updating-droidpod). Two switches under **Settings → Updates** turn off the daily
check and updates by agents.

For a manual update, install the matching APK from the [latest release](https://github.com/HyunSeob/droidpod/releases/latest)
over the existing app. If you [built your own copy](development.md#build-from-source), use the same signing key
to build its update. An official APK cannot replace a copy signed with another key.
