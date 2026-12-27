# Product

<!-- impeccable:product-schema 1 -->

## Platform

android

## Users

Developers and power users leave a spare Android phone plugged in and use an AI agent
to operate it remotely. They spend most of their time in the agent, opening DroidPod
to pair a client, review access, take over a task or fix a connection.

## Product Purpose

Give an agent access to native Android apps and a managed browser while the phone owner decides what it can
see and do. The owner should be able to install one APK, connect a client, verify the
connection and stop access from the phone.

## Positioning

The phone hosts its own remote MCP server. The connection works without a computer,
USB debugging, root, Shizuku or a separate DroidPod relay. The owner chooses
[Public Funnel or Tailnet Only](docs/setup.md#network-mode-public-funnel-or-tailnet-only)
according to where the client runs.

## Operating Context

- **First use.** Guide the owner through sideloading, restricted settings, Android
  permissions and Tailscale. Explain each permission where it is requested. Show
  the owner how to choose protected apps before pairing.
- **Daily use.** Make connection status, the MCP URL and the pairing code easy to
  find on a phone sitting on a desk. Keep Pause within reach. Help a returning
  owner identify the next step when the phone is unreachable.
- **Browser access.** Make the device, requesting client and permissions clear at
  consent. Distinguish agent permissions from [owner control](docs/take-control.md)
  and make the consequences of returning control visible.

## Capabilities and Constraints

- The [MCP reference](docs/tools.md) covers screen reading, app control, notifications,
  single-use notification buttons, files, checked TypeScript and the managed browser. [Webhooks](docs/webhook.md) forward notifications to an owner-selected endpoint.
- Android permissions, device power management and lock state affect what works.
  Use [device compatibility](docs/troubleshooting.md#device-compatibility) to qualify claims.
- Follow the [security model](docs/security.md) and [implementation constraints](AGENTS.md).
  Use native Android framework views and self-contained browser pages for consent.
  The [Gradle build](docs/development.md#build-from-source) packages Cefrium.
- See [Take Control](docs/take-control.md) for the floating preview and browser handoff
  and the [API contract](contract/README.md) for current behavior. The plans for the
  [interface](plans/droidpod-1.0.md), [owner handoff](plans/take-control.md)
  and [browser](plans/droidpod-browser.md) are historical.

## Brand Commitments

Use concise, factual copy. English is the fallback for [localized interfaces](TRANSLATING.md).
Use illustrative data in examples. Never publish private device details, credentials,
invented usage numbers or unverified compatibility claims.

## Product Principles

1. Show the next action and how to verify it. Once setup succeeds, prioritize status and controls.
2. Make access understandable before approval and easy to withdraw afterwards.
3. Keep device identity and visual cues consistent across Android and the browser.
4. Follow the [design system](DESIGN.md) for native interaction, readable type and touch targets.
