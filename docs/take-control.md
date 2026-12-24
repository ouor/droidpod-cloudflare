[DroidPod](../README.md) / [Documentation](../README.md#documentation)

# Take Control

Use a trusted browser on a separate device. The viewer can operate DroidPod,
see the pairing code and access apps and notifications protected from agents.
**After five minutes without input, agents may regain access even if you close the tab.**

## Before you start

- Unlock the phone. Android 9–10 also need [local capture consent](troubleshooting.md#screenshot-consent).
  Secure windows stay hidden, including DroidPod on Android 11–12.
- Public Funnel works in Safari. Tailnet Only requires a route into the tailnet.
- Takeover and return leave [black screen mode](security.md#display-controls) unchanged.
  On Android 13, double-tap the phone to uncover it. On Android 14+ the viewer
  can show one full-screen app until a keyboard or dialog interrupts.

## Set up a passkey

1. Replace `/mcp` on the phone’s HTTPS host with `/take#setup`. Alternatively,
   select **Remember this browser** during pairing and **Set up Take Control
   with a passkey** after Device Flow approval. Direct sign-in with the pairing
   code or passkey lasts up to 30 days.
2. Choose **Save a passkey** on a device you’ll have with you. From a PC,
   choose another device if offered and scan the system QR code with your phone.
   Test sign-in before leaving. Changing hostnames can require a new passkey.

## Take over the phone

Open an agent invitation or bookmark `/take` on that same host. Sign in
with a passkey if needed, check the host and client, then choose **Take control**.
A link preview does nothing.
Tap or swipe on the viewer. Use the keyboard button to replace the focused field’s text. Two fingers zoom or pan the viewer.

## Return control

Agents and webhooks are blocked during takeover. Hide private content, including
visible notifications. Choose **End** or **Return**,
check the device and requesting agent, then confirm or cancel. Agents regain
screen access on return. Notifications posted during control stay out of the feed
and webhook, but the app itself may still show the content.

**Automatic return.** Taking control, reconnecting or sending successful input
starts a five-minute timer. Watching or closing the tab does not reset it.
DroidPod may wake the display. It presses Home once and waits up to 10 seconds
for the launcher. Home leaves widgets, recent tasks and notifications intact.

Agents stay blocked unless the owner session is valid and Android confirms an
unlocked Home screen. A delay of 30 seconds or more cancels automatic return,
as do pause, revocation and restart.

## Reconnect or end a session

If disconnected, reopen `/take` and reconnect explicitly. If a previous
connection is still active, wait 15 seconds. You can also end the session in the
DroidPod app. **Revoke All** invalidates all owner sessions and removes
passkey registrations on the phone. Use the pairing code for recovery.

## Connection and latency

**TS Direct** and **TS Relay** estimate the Tailscale route. **P2P** means
WebRTC carries the screen and inputs. Public Funnel tries WebRTC after the first
frame. Cloudflare STUN sees public IPs and ports only. The authenticated viewer
may also receive local addresses. HTTPS continues if P2P fails and is always
used in Tailnet Only mode.

Milliseconds measure time to the first corresponding screen update. At about
three frames per second, the image may still be stale. Verify the result before
repeating a tap, especially after disconnecting. The viewer never retries uncertain taps.
