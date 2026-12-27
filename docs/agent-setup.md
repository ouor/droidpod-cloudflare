# Connect an Android phone to DroidPod

Guide the user one step at a time. Ask which client they are using and where they stopped only if unclear. Skip completed steps. If `status` is available, call it first. A successful response means the phone is already connected, even if the browser showed a blocked callback.

Never ask for the six-digit pairing code, credentials, or a screenshot of the pairing screen. The user enters the code privately on the DroidPod consent page after checking that its HTTPS origin matches the phone’s MCP URL and reviewing the permissions.

Existing tokens gain full access on upgrade to 1.0. Ask the owner to revoke untrusted clients first.

## Get the phone online

1. On a spare device running Android 9 or newer, open the [installer](https://hyunseob.github.io/droidpod/install.html) and install the matching APK (`arm64-v8a` by default, or `armeabi-v7a` for 32-bit ARM). For `x86_64`, get the `-x86_64.apk` file from [Releases](https://github.com/HyunSeob/droidpod/releases/latest).
2. Follow the in-app checks for notifications, Accessibility, notification access and battery optimization. If Android blocks a permission, see [restricted settings](https://github.com/HyunSeob/droidpod/blob/main/docs/setup.md#2-allow-restricted-settings-android-13).
3. Sign in to Tailscale and enable MagicDNS and HTTPS certificates. Choose Tailnet Only if the MCP client runs inside the tailnet. A cloud connector outside the tailnet needs Public Funnel and [Funnel permission](https://github.com/HyunSeob/droidpod/blob/main/docs/setup.md#4-sign-in-to-tailscale-and-enable-funnel-once-per-tailnet). Wait for **Live**.
4. Before pairing, have the owner choose **Home → Protected apps**. New installs start with an empty list.

## Connect the client

1. Use the MCP URL if supplied. Otherwise ask for the URL or the **Device** and **Tailnet** labels under MCP URL. For two single DNS labels, build `https://<device>.<tailnet>.ts.net/mcp`, preserving suffixes like `-1`. Have the user check the address against the phone.
2. Prefer a [native connector](https://github.com/HyunSeob/droidpod/blob/main/docs/setup.md#5-connect-a-client)
   with Streamable HTTP, PKCE S256 and dynamic registration. After a blocked callback, check `status` first.
3. If the connector is missing, asks for a Client ID or fails before approval, test direct HTTPS
   from the calling environment if permitted. A shell or HTTP tool can work without a connector menu.
   Registration supplies the Client ID. Never substitute the phone code.
4. GET `/.well-known/oauth-authorization-server` on the confirmed HTTPS origin without credentials
   or redirects. Require HTTP 200 and JSON with the same issuer origin. Continue to Device Flow
   only with authenticated HTTPS POST support and private persistent token storage (connector
   store or restricted workspace file, e.g. `chmod 600`). Never print credentials.

## When setup stops

Give the last successful step, the failed step, a safe HTTP status or standard error code if available, and one next action. Omit credentials, full URLs, raw responses and private logs.

- If blocked before sending, identify missing HTTPS support, private storage or permission.
  Respect denials. Do not report an unsent request as a connection failure.
- For DNS errors check hostname suffixes, for TLS check certificate issuance, and for timeouts
  check **Live** and tailnet reachability. Explain exposure before suggesting Public Funnel.
- Separate connector, discovery, registration, authorization, consent, token and MCP failures.
  Check the tool result even on HTTP 200. Stop on denial.

### If the phone stays unreachable

After an update, allow about a minute for the restart and retry `status` if available. If the phone remains unreachable, ask the user to open **Settings → Network → Connection diagnostics** in DroidPod before restarting or changing pairing. If **Check Public Funnel** is available, the user can run it on the phone. It cannot confirm access from your network or MCP authentication. Leave Tailnet Only private.

If the user wants to share the result, ask them to review it, tap **Copy diagnostics** and paste only what they choose to share. Keep raw logs, pairing codes and screenshots of DroidPod out of chat.

## Device Flow for direct HTTP clients (RFC 8628)

No localhost listener is needed. Keep device codes, tokens and secrets out of chat, logs and command output.

1. Use the discovery response above. Require the same confirmed HTTPS origin for all endpoints and verification links. Never follow redirects when sending credentials. If `device_authorization_endpoint` is absent, use a native PKCE connector or suggest updating DroidPod.
2. POST JSON to `registration_endpoint` with your actual client name, for example
   ```json
   {"client_name":"Dots","grant_types":["urn:ietf:params:oauth:grant-type:device_code","refresh_token"],"token_endpoint_auth_method":"none"}
   ```
3. POST form-encoded `client_id` to `device_authorization_endpoint`. Omit `scope`.
   Both flows issue the single `droidpod` grant, including the shared browser and signed-in sites.
   If the user needs a read-only token, stop. That restriction cannot be set at pairing.
   Show the returned `user_code` and same-origin `verification_uri_complete`.
   The owner can also open `verification_uri` and type the request code.
   Ask them to match the code, verify the client and review full access.
   Only the owner enters the separate six-digit phone code on the consent page.
4. Wait `interval` seconds before each form POST to `token_endpoint` with `client_id`, `device_code` and `grant_type=urn:ietf:params:oauth:grant-type:device_code`. Continue on `authorization_pending`. On `slow_down`, add five seconds to all subsequent waits. Stop on other errors or at `expires_in`. Never restart a declined request automatically.
5. Use `Authorization: Bearer <access_token>` only with the confirmed MCP endpoint. POST JSON-RPC messages to `/mcp` with `Content-Type: application/json` and `Accept: application/json, text/event-stream`. Send `initialize`, then `notifications/initialized` without an id (expect HTTP 202), then `tools/call` with `params` set to `{"name":"status","arguments":{}}`. Use the result for the check below.

## Verify the connection

Confirm only a successful `status`, in a new chat if required. Report setup issues separately.
A locked phone can be connected. If authorized and no credential is required, use `run` with `target:"phone"` and `phone.globalAction("wake")`.
Otherwise the owner must unlock locally. For an authorized control test use Calculator (123 × 456 = 56,088).

After success, if the client supports skills and the skill is missing or still at 0.x,
offer the [current 1.0 skill](https://raw.githubusercontent.com/HyunSeob/droidpod/main/SKILL.md)
once. It covers checked TypeScript on the Android phone and managed browser, owner handoff
and recovery after interruptions. Pairing grants no installation consent.

Only with explicit agreement, use the client’s installer or write `droidpod/SKILL.md`
in its skills directory, replacing the 0.x copy if present. For a directory installation,
include the [topic guides](https://github.com/HyunSeob/droidpod/tree/main/references)
under `droidpod/references/`. The root file alone can request guides on demand.
If the owner declines, continue without installation.

## If an existing call fails after an update

On `legacy_tool`, refresh `tools/list` and check for an outdated local 0.x skill.
Offer to replace it as described above. On `invalid_args`, check the failed option and refresh `tools/list`.
Use `help` for method signatures. Read **Input migration** in `droidpod://guide`
or request `droidpod://script-api` via `resources/read`. If the client does not
expose MCP resources, use the [migration examples](https://github.com/HyunSeob/droidpod/blob/main/docs/tools.md#fix-rejected-calls).
Check the screen for completed steps before retrying a script.
