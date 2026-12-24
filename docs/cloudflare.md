# Cloudflare Tunnel instead of Tailscale

This fork reaches the phone through a [Cloudflare Tunnel](https://developers.cloudflare.com/cloudflare-one/networks/connectors/cloudflare-tunnel/).
Everything else is upstream DroidPod. Where another document here or in upstream's guides says
Tailscale, Funnel or tailnet, this page applies instead.

## Set it up

You need a domain on Cloudflare.

1. In the Cloudflare dashboard, create a tunnel of the *Cloudflared* type. Copy the install command it
   shows, or only the token in it. Do not run the command anywhere.
2. Add a public hostname to the tunnel, such as `phone.example.com`. The dashboard asks for a service
   address; enter `http://localhost:80`. It is never used.
3. In DroidPod, open **Settings → Network**, paste the command or the token and tap **Save & Restart**.
   Enter the hostname too if the tunnel has more than one.

The MCP URL is `https://<hostname>/mcp`. Use one tunnel per phone: Cloudflare spreads requests over
everything that is connected with the same token.

Do not put a Cloudflare Access policy, a challenge or a cache rule on the hostname. An MCP client cannot
pass them, and DroidPod does its own sign-in.

## What is different from Tailscale Funnel

- **Cloudflare can read the traffic.** With Funnel, TLS ends on the phone. With a tunnel it ends at
  Cloudflare's edge, so Cloudflare can technically see screens, typed text, access tokens and the pairing
  code. If that is not acceptable, use upstream.
- There is no Tailnet Only mode. The address is always public; OAuth and pairing protect it as before.
- The connection goes out to Cloudflare over TCP port 7844. A network that blocks it blocks DroidPod.
- Cloudflare ends a request that gets no answer for about 100 seconds. For an MCP call that takes longer
  than 40 seconds, DroidPod therefore sends line breaks ahead of the JSON answer. The status is then
  always 200.
- Cloudflare limits the size of a request body (100 MB on the free plan).
- A webhook cannot reach a tailnet address.

## How it works

`tsfunnel/internal/cloudflare` connects to the edge with the packages of
[cloudflared](https://github.com/cloudflare/cloudflared) 2026.12.2 (Apache-2.0, license next to the
code). It keeps two HTTP/2 connections and hands each request to DroidPod's handler in the same process. There is no
`cloudflared` process and no local port for the tunnel, so no other app on the phone can connect to the
MCP server or pose as it.

It answers only for the published hostname, redirects plain HTTP, and refuses WebSocket and TCP streams.
The token is kept in the app's private preferences, goes to `tsfunnel` in its environment and is never
logged. The settings field is a password field, which DroidPod never reads back to a client. Errors
reach the app as fixed codes (`TUNNEL_ERROR=`), never as text from Cloudflare.

`tsnet` is still compiled in, because removing it would mean editing many upstream files. It is never
started.

## Package name and signing

The app installs as `com.ouor.droidpod`, next to upstream's app if that is there. Only `build.sh` renames
it: the manifest and the Java packages keep upstream's name, so that merges stay small. In an `adb`
command a component is therefore `com.ouor.droidpod/me.hyunseob.droidpod.MainActivity`.

DroidPod recognizes its own screens and notifications by package name and view id, and hides the pairing
code there. The manifest, the resource table and `BridgeService.PACKAGE` must therefore change together.
`PACKAGE` asks Android for the name, and the check script guards the other two.

`./scripts/build-signed.sh` builds with the key described in [SIGNING.md](../signing/SIGNING.md) and
deletes the APK if the certificate is not the one in `signing/release.crt`. Plain `build.sh` still signs
with a local debug key.

## Merging an upstream release

The fork's code is in files upstream does not have:

| Path | What |
| --- | --- |
| `tsfunnel/internal/cloudflare/` | the tunnel, independent of the rest |
| `tsfunnel/cloudflare.go` | connects it to `App` |
| `android-app/src/me/hyunseob/droidpod/Cloudflare*.java` | settings, events, the settings card |
| `android-app/test-robolectric/…/CloudflareScreenTest.java` | tests the settings card |
| `android-app/cloudflare/` | the fork's texts (`res`), those that replace upstream's (`overrides`), and a test |
| `scripts/check-cloudflare.py`, `docs/cloudflare.md` | |
| `signing/`, `scripts/build-signed.sh` | the owner's certificate and the signed build |

These are the only places where it touches upstream's files:

| File | Hook |
| --- | --- |
| `tsfunnel/main.go` | `if cloudflareOnly { … }` before the `tsnet.Server` |
| `tsfunnel/funnel_check.go` | `publicHostname(…)` instead of the `.ts.net` check |
| `tsfunnel/go.mod`, `go.sum` | cloudflared and its `quic-go` replacement |
| `contract/events.txt` | the `TUNNEL_ERROR=` line |
| `TsSupervisor.java` | `CloudflareTunnel.putEnv` after `TS_MODE` |
| `BridgeService.java` | `CloudflareTunnel.handleEvent` at the top of `handleTsEvent` |
| `BridgeService.java` | `PACKAGE = CloudflareTunnel.appId()` |
| `MainActivity.java` | `CloudflareUi.install` on the Network card, `CloudflareUi.adjust` around `MainUi.of` |
| `build.sh` | `--rename-manifest-package` and `--rename-resources-package` |
| `.gitignore` | the key and its password in `signing/` |
| `build.sh`, `test-robolectric.sh` | compile those texts and pass them to `aapt2 link` |
| `README.md`, `AGENTS.md`, `ci.yml` | a pointer to this page, and one step |

To merge:

1. `git remote add upstream https://github.com/HyunSeob/droidpod` (once), then
   `git fetch upstream --tags` and `git merge vX.Y.Z`.
2. For a conflict in `go.mod` or `go.sum`, take upstream's side, then run
   `go get github.com/cloudflare/cloudflared@73fc76dfd2d2`, add the `replace` for `quic-go` again and run
   `go mod tidy`.
3. Run `python3 scripts/check-cloudflare.py -v`. It fails if a hook or a replaced text is gone, and lists
   upstream texts that name Tailscale.
4. Run the tests of `AGENTS.md` and `./android-app/cloudflare/test.sh`.

`test-robolectric.sh` leaves the replacements out. Upstream's screen tests thus see upstream's texts and
Network card, and their recordings in `golden/` stay as upstream made them. The tunnel's own card
is tested by `CloudflareScreenTest`.

The app still looks for new upstream releases. It cannot install them, since the signature differs; the
notice tells you that there is something to merge.
