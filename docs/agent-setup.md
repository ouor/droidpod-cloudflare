# DroidPod Agent Connection Reference

This document is the connection and OAuth 2.0 protocol reference for [DroidPod](https://github.com/HyunSeob/droidpod) (MCP Registry: `io.github.HyunSeob/droidpod`), a self-hosted remote MCP server that runs on the user’s own Android device over Tailscale HTTPS.

- **Standards:** MCP Streamable HTTP secured by OAuth 2.0 Discovery (RFC 8414), Dynamic Client Registration (RFC 7591), Authorization Code with PKCE S256 (RFC 7636), and Device Authorization Grant (RFC 8628).
- **Owner authorization:** Pairing a new client requires the device owner to review full device and managed-browser access and enter the six-digit pairing code shown in DroidPod directly on the device’s own HTTPS consent page (already paired clients reconnect with OAuth tokens). Clients never collect the pairing code, credentials, or screenshots of DroidPod’s own UI.
- **Scope of this guide:** Use this reference only when the device owner asks to set up or connect their own DroidPod server. When no built-in remote MCP connector is available, direct HTTP pairing requires outbound HTTPS requests and private local token storage; if a client’s security policy, sandbox, or missing capabilities disallow those, stop and report which requirement is unavailable rather than attempting workarounds.

When assisting the owner, work one step at a time and skip completed steps. Ask which client they are using and where they stopped only if unclear. If `status` is already available, call it first: a successful response means the device is already connected, even if the browser showed a blocked localhost callback.

Existing tokens gain full access on upgrade from 0.x to 1.0. Remind the owner to revoke untrusted clients first.

## Get the phone online

1. On a spare device running Android 9 or newer, open the [installer](https://hyunseob.github.io/droidpod/install.html) and install the matching APK (`arm64-v8a` by default, or `armeabi-v7a` for 32-bit ARM). For `x86_64`, download the `-x86_64.apk` file from [Releases](https://github.com/HyunSeob/droidpod/releases/latest).
2. Complete the in-app checks for notifications, Accessibility, notification access and battery optimization. If Android blocks a permission, see [restricted settings](https://github.com/HyunSeob/droidpod/blob/main/docs/setup.md#2-allow-restricted-settings-android-13).
3. Sign in to Tailscale and enable MagicDNS and HTTPS certificates. Choose **Tailnet Only** if the MCP client runs inside the tailnet. A cloud connector outside the tailnet needs **Public Funnel** and [Funnel permission](https://github.com/HyunSeob/droidpod/blob/main/docs/setup.md#4-sign-in-to-tailscale-and-enable-funnel-once-per-tailnet). Wait for **Live**.
4. Before pairing, have the owner configure **Home → Protected apps**. New installs start with an empty list.

## Connect the client

1. **Confirm the MCP URL.** Use the MCP URL supplied by the owner, or build `https://<device>.<tailnet>.ts.net/mcp` from the single **Device** and **Tailnet** DNS labels shown under MCP URL (preserving suffixes such as `-1`). Have the owner verify the URL against the phone before sending any request.
2. **Built-in MCP connector (preferred).** Use a [native remote MCP connector](https://github.com/HyunSeob/droidpod/blob/main/docs/setup.md#5-connect-a-client) that supports Streamable HTTP, PKCE S256 and dynamic client registration. If the browser reports a blocked localhost callback after approval, call `status` first to check whether pairing succeeded.
3. **Direct HTTPS client (when no connector is available).** Environments that allow outbound HTTPS requests and private persistent token storage (a connector store or a restricted workspace file, e.g. `chmod 600`, never printed to chat or logs) can connect directly using OAuth 2.0 Device Flow (RFC 8628) below. Dynamic registration supplies the `client_id`; never enter the phone’s pairing code as a Client ID or secret.
4. **Discovery check.** Send an unauthenticated `GET /.well-known/oauth-authorization-server` to the confirmed HTTPS origin without following redirects. Require HTTP 200 and JSON whose `issuer` matches the confirmed HTTPS origin. Proceed to Device Flow only when both outbound HTTPS POST and private token storage are permitted by the environment.

## When setup stops

Report the last successful step, the failed step, a safe HTTP status or standard error code if available, and one clear next action. Omit credentials, full URLs, raw responses and private logs.

- **Blocked before sending:** State whether outbound HTTPS, private token storage, or environment policy prevented the request. Respect denials and do not report an unsent request as a network failure.
- **Network or TLS errors:** For DNS errors check hostname suffixes (such as `-1`); for TLS check HTTPS certificate issuance; for timeouts check **Live** status and tailnet reachability. Explain public exposure before suggesting **Public Funnel**.
- **Protocol failures:** Separate connector, discovery, registration, authorization, consent, token and MCP failures. Inspect tool results even on HTTP 200, and stop on denial.

### If the phone stays unreachable

After an update, wait about a minute for the restart and retry `status` if available. If the phone remains unreachable, have the owner open **Settings → Network → Connection diagnostics** in DroidPod before restarting or changing pairing. When **Check Public Funnel** is available, the owner can run it on the phone; it tests only the phone’s route to `/health` and cannot confirm client-side reachability or MCP authentication. Leave **Tailnet Only** private.

If the owner chooses to share diagnostics, they can review the report, tap **Copy diagnostics**, and paste only what they choose to share. Keep raw logs, pairing codes and screenshots of DroidPod out of chat.

## Device Flow for direct HTTP clients (RFC 8628)

Device Flow requires no localhost listener. Keep device codes, tokens and secrets out of chat, logs and command output.

1. **Verify endpoints.** Use the discovery metadata from `/.well-known/oauth-authorization-server`. Require the same confirmed HTTPS origin for all OAuth endpoints and verification links, and never follow redirects when sending credentials. If `device_authorization_endpoint` is absent, use a native PKCE connector or ask the owner to update DroidPod.
2. **Dynamic client registration (RFC 7591).** `POST` JSON to `registration_endpoint` with the actual client name, for example:
   ```json
   {"client_name":"Dots","grant_types":["urn:ietf:params:oauth:grant-type:device_code","refresh_token"],"token_endpoint_auth_method":"none"}
   ```
3. **Device authorization (RFC 8628).** `POST` form-encoded `client_id` to `device_authorization_endpoint` and omit `scope`. Both PKCE and Device Flow issue the single `droidpod` grant, covering the phone and the shared managed browser (including signed-in sites). If the owner requires read-only access, stop — that restriction cannot be set at pairing. Present the returned `user_code` and same-origin `verification_uri_complete` (the owner may also open `verification_uri` and enter `user_code`). Ask the owner to verify the HTTPS host, match `user_code`, confirm the client name, review full access, and enter the separate six-digit phone pairing code privately on the consent page.
4. **Token polling.** Wait `interval` seconds before each form-encoded `POST` to `token_endpoint` with `client_id`, `device_code` and `grant_type=urn:ietf:params:oauth:grant-type:device_code`. Continue on `authorization_pending`. On `slow_down`, add five seconds to all subsequent waits. Stop on other errors or when `expires_in` elapses. Do not restart a declined request automatically.
5. **MCP verification.** Send `Authorization: Bearer <access_token>` only to the confirmed `/mcp` endpoint. `POST` JSON-RPC messages with `Content-Type: application/json` and `Accept: application/json, text/event-stream`: send `initialize`, then `notifications/initialized` without an `id` (expect HTTP 202), then `tools/call` with `params` set to `{"name":"status","arguments":{}}`.

## Verify the connection

Confirm connectivity only after a successful `status` response (in a new chat if the client requires one), and report any setup issues separately.

A locked phone can still be connected. When authorized and no credential is required, `run` with `target:"phone"` and `phone.globalAction("wake")` can wake the device; otherwise the owner unlocks it locally. For an optional control check after authorization, test Calculator (`123 × 456 = 56,088`).

Once connected, the server itself exposes workflow documentation through `help` and the `droidpod://guide` / `droidpod://script-api` MCP resources. For clients that use local skill files, the optional [DroidPod skill](https://github.com/HyunSeob/droidpod/blob/main/SKILL.md) and [topic guides](https://github.com/HyunSeob/droidpod/tree/main/references) are also available in the repository; pairing alone grants no permission to download or write local skill files.

## If an existing call fails after an update

- **`legacy_tool`:** Refresh `tools/list` and check whether an outdated local 0.x `droidpod/SKILL.md` is installed. Only with the owner’s explicit consent, replace an existing 0.x copy with the [current 1.0 skill](https://github.com/HyunSeob/droidpod/blob/main/SKILL.md) (and [topic guides](https://github.com/HyunSeob/droidpod/tree/main/references) under `droidpod/references/` for directory installations); otherwise leave local files unchanged.
- **`invalid_args`:** Inspect the rejected option, refresh `tools/list`, and use `help` for method signatures. Read **Input migration** in `droidpod://guide` or fetch `droidpod://script-api` via `resources/read`. If the client does not expose MCP resources, see the [migration examples](https://github.com/HyunSeob/droidpod/blob/main/docs/tools.md#fix-rejected-calls).
- Before retrying an interrupted script, inspect the current screen or browser state for completed steps.
