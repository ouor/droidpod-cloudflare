[DroidPod](../README.md) / [Documentation](../README.md#documentation)

# Developing DroidPod

Follow the [documentation guidelines](../DOCUMENTATION.md) when changing behavior or writing guides.

## Architecture

```
MCP client (Claude / ChatGPT / Meta Muse / ...)
  │  HTTPS · Streamable HTTP MCP · OAuth 2.0 (PKCE S256 or Device Flow, dynamic client registration)
  ▼
Tailscale Funnel edge (:443)          relays the encrypted TCP stream; TLS ends on the phone
  │  WireGuard / DERP                 (Tailnet Only mode skips the edge: tailnet devices connect directly)
  ▼
Android phone ── one APK (me.hyunseob.droidpod)
  ├─ libtsfunnel.so          Go: tsnet + Funnel + ACME, OAuth server, MCP server, webhook sender
  │     ├─ 127.0.0.1:18787   → RPC to the app
  │     └─ 127.0.0.1:18788   ← control from the app: clients, revoke, pause, webhook deliveries
  │        (both sealed with a per-launch secret that never travels: other apps on the phone
  │         can neither call them nor pose as either end)
  ├─ BrowserActivity         private viewer for watching, taking control and browsing locally
  └─ BridgeService           foreground service, supervises libtsfunnel.so
        ├─ PhoneAccessibilityService   screen tree, click / type / scroll / wait, screenshot
        │     └─ BrowserPipOverlay     floating preview of the active browser tab
        ├─ NotificationBridgeService   notifications, single-use actions, RemoteInput replies, webhook push
        └─ BrowserRpc                  managed browser tasks and owner handoff (Cefrium)
```

## MCP API design

Keep independent effects separate. For example, a phone `screenshot` returns a
client-bound `file_id`. [Saving it](tools.md#file-transfers)
requires `files` and a paired client. Combine operations only when separate calls
would lose a guarantee. Explain partial failures, permissions and safe retries.

### Tool arguments and defaults

1. Publish each tool’s object `inputSchema` through [`tools/list`](https://modelcontextprotocol.io/specification/2026-07-28/server/tools).
   Specify types, inclusive bounds, enums, modes and required keys. Close nested
   option objects with `additionalProperties: false`. Leave data inside script `args`
   open to all JSON values. For [host compatibility](https://github.com/anthropics/claude-code/issues/84056),
   put `allOf`, `anyOf` and `oneOf` below the root using object `if`/`then` guards.
2. Apply defaults only to absent keys. Validate zero, false and empty strings as supplied.
   Publish a `default` only if valid in every mode. Describe conditional defaults in prose.
   Null options require explicit types, documented semantics and tests. None currently allow null.
3. Align `mcp_tools.go`, `mcp_conditions.go`, `mcp_validate.go`, Android and JS wrappers.
   Register phone methods in `script_api_registry.go` with a signature, input
   contract, example and Goja binding. Keep them behind `run`. Verify the
   generated `help` and `droidpod://script-api` declarations. TypeScript preflight
   uses libtsgo with Goja’s ES2020 declarations. Validate options before any
   RPC or lease and again at each script step. Check live
   bounds and Android regexes on device. Schema lengths count code points. Enforce
   script byte limits (UTF-8) and regex limits (UTF-16) separately.
4. Test each mode with missing, null, mistyped, empty, false, conflicting, unknown
   and boundary values, including nested options and adjacent out-of-range values.
   Test default-filling clients and JS shorthands (`read` defaults to JSON, `wait` skips the tree).
   Verify no effects on rejection. Identify the option, suggest a correction and
   preserve earlier outcomes. Update and [validate the contract](../contract/README.md).
   Rejecting accepted calls requires a [minor release](#versions-and-releases).
   Keep [migration examples](tools.md#fix-rejected-calls) out of discovery, initialization,
   the installed skill and successful responses.

### Request timeouts and tool deadlines

Document units, bounds, omission, zero and expiry. A zero wait checks once.
A missed condition in `phone.wait` throws `wait_timeout`. [Script deadlines](scripts.md#timeouts-and-recovery) expire with `script_timeout`.
Owner stop returns `script_interrupted`.

Keep client [request timeouts](https://modelcontextprotocol.io/specification/2026-07-28/basic/utilities/cancellation#timeouts),
script deadlines and Android RPC budgets (normally 15 s, 45 s for `read_list`)
independent. Propagate and test cancellation with and without a deadline.
Check the screen or `status.last_actions` before retrying a cancelled input.

For browser changes, review the [browser RPC contract](../android-app/BROWSER_RPC.md).
Keep phone idle return separate from explicit browser return.
Run `node --test tsfunnel/*.test.mjs` for the owner viewer.

## Android tests

From the repository root, run `./android-app/test.sh` for JVM and local link tests.
Run `./android-app/test-robolectric.sh` for the activity and service tests. The second
command also needs the Android build prerequisites below, but no `libtsfunnel.so`. It tests
the managed browser's page scripts in a real Chromium: the one in `CHROME_BIN`, or a Chrome or
Chromium that is installed. Without one, those tests are skipped, except in CI, where they fail.

### Checking AMOLED black screen on a phone

Test on Android 13 and a newer release. Use a harmless app that counts taps and shows
the result of a swipe. Record the panel with a second camera to catch brief flashes.

1. Start the curtain under **Settings → Display**. Check the standby label, the agent
   name during control and the new position after 30 seconds. Repeat with the normal
   control indicator off. A local single tap should leave the counter unchanged.
2. Send a coordinate tap, double tap, swipe, hold-and-drag and pinch. Check the target
   app after each. Rotate during a gesture and verify that a local tap near each edge
   stays on the curtain. Double-tap locally to exit, then verify access still works.
3. Repeat captures with the curtain up. Check for no flash even on failure. Expect
   `unsupported` on Android 13. On Android 14+, verify the full-screen app image and
   coordinate mapping, then open a keyboard or dialog and verify capture is refused.
4. In separate sessions, press Volume Down twice, lock the phone, let it sleep, open
   a protected app and stop the service. Check that the curtain stays off on return.
   The shortcut must leave access paused until the owner resumes it. Check that the
   previous hardware shortcut setting still applies after exit.

## Build from source

Requirements: Go (the version in [`tsfunnel/go.mod`](../tsfunnel/go.mod); older toolchains download it
automatically), JDK 25 or newer, and the Android SDK with `platforms;android-36` and `build-tools;36.0.0`
(newer versions also work). The managed browser's engine is compiled for Java 25; the app's own code stays
at Java 17. `build.sh` runs the Gradle wrapper, which downloads the right Gradle, the Android plugin and the
engine (about 43 MB for the shared SDK plus 90 MB per ABI) once and keeps them in `~/.gradle`.

```bash
# 1. Test, then cross-compile the embedded server for arm64-v8a with CGO off.
cd tsfunnel
go vet ./... && go test -race ./...
CGO_ENABLED=0 GOOS=android GOARCH=arm64 go build -ldflags="-s -w" -o libtsfunnel.so .

# 2. Build and sign the APK → android-app/build/droidpod.apk
cd ../android-app
./build.sh

# 3. Install (keeps the Tailscale login and all settings on updates)
adb install -r build/droidpod.apk
```

`build.sh` finds the SDK through `ANDROID_HOME` / `ANDROID_SDK_ROOT` (falling back to
`~/Library/Android/sdk` on macOS and `~/Android/Sdk` on Linux) and the JDK through `JAVA_HOME` (falling
back to Homebrew's `openjdk@25` on macOS and the `javac` on your `PATH` elsewhere). To check what
an APK holds, run `python3 scripts/check-apk.py android-app/build/droidpod.apk arm64-v8a`.

**32-bit ARM (`armeabi-v7a`) devices.** For spare phones running a 32-bit Android build, cross-compile
`tsfunnel` with an Android NDK clang (`android/arm` requires CGO external linking) and pass
`TARGET_ABI=armeabi-v7a` to `build.sh` (which checks that `libtsfunnel.so` matches `TARGET_ABI`):

```bash
cd tsfunnel
CGO_ENABLED=1 GOOS=android GOARCH=arm GOARM=7 \
  CC=<ndk>/toolchains/llvm/prebuilt/<host>/bin/armv7a-linux-androideabi28-clang \
  go build -ldflags="-s -w" -o libtsfunnel.so .

cd ../android-app
TARGET_ABI=armeabi-v7a ./build.sh
```

**64-bit x86 (`x86_64`) devices and emulators.** For an Android `x86_64` system image, use
Go's `android/amd64` target and the NDK compiler for API 28. On Linux with `ANDROID_NDK_HOME` set:

```bash
cd tsfunnel
CGO_ENABLED=1 GOOS=android GOARCH=amd64 \
  CC="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/x86_64-linux-android28-clang" \
  go build -trimpath -ldflags="-s -w" -o libtsfunnel.so .

cd ../android-app
TARGET_ABI=x86_64 ./build.sh
```

**Signing.** Without further configuration the APK is signed with a debug key that `sign.sh` creates in
`android-app/debug.keystore`. Android only installs an update over an app signed with the same key, so keep
that file. To sign with your own key:

```bash
KEYSTORE_PATH=/path/to/release.keystore KEYSTORE_PASS=... KEY_ALIAS=... KEY_PASS=... ./build.sh
```

`build.sh` does not hand these variables to Gradle. To keep the key out of the build altogether, as
`release.yml` does, build with `SIGN=no ./build.sh` and sign in a second step with the variables above:
`./sign.sh build/outputs/apk/release/droidpod-release-unsigned.apk build/droidpod.apk`.

## Sensitive App Guard

Only owners choose protected packages and prefixes. Reject PRs adding apps,
prefixes or regional catalogs. Test picker and enforcement changes with explicit rules. Keep the upgrade snapshot in `DroidPodApplication`
frozen. Fresh installs start empty.

## Versions and releases

For app PRs, check **Minor** if any answer is yes or uncertain. Otherwise check
**Patch**. Docs, tests and CI alone need no choice.

1. **New?** Can people do something they could not do before: a tool, an option, a setting, a screen, a script
   function?
2. **Breaking?** Could an agent, a saved script or a webhook receiver that works today stop working: a name or a
   meaning changes, something is removed, something accepted is now refused? This covers tool names and arguments,
   result fields, error codes, the script API, the OAuth endpoints and the webhook payload.
3. **Different by default?** Does a default, a permission, or what DroidPod protects or allows change?

Restoring documented behavior or adding a translation normally qualifies as a patch.
Review the choice against the diff. [CI](../.github/workflows/release-choice.yml)
requires one choice for app changes and [rejects a patch](../scripts/release-bump.py)
that changes recorded tools, MCP resources or capabilities, Android permissions or SDK levels.

[Releases](../.github/workflows/release.yml) run daily at 00:23 UTC when the app changes.
A batch is minor unless every PR is a patch. Major versions require an explicit choice.
Use the first command to preview the next version. Run the others only at the owner’s request.

```bash
git fetch origin --tags && python3 scripts/release-bump.py next --head origin/main
gh workflow run release.yml                 # the same decision, right away
gh workflow run release.yml -f bump=minor   # or patch, or major: your decision
```

Leave versions to [the workflow](../scripts/bump-version.py). It resumes incomplete
releases, tests, builds and publishes to GitHub Releases and the MCP Registry.
Write user-facing PR titles for the release notes. Only the latest release receives fixes.

**Updater requirements**

- The newest full release is at `releases/latest` and its tag is `vX.Y.Z`.
- It holds `droidpod-<tag>.apk`, `droidpod-<tag>-armeabi-v7a.apk` and `droidpod-<tag>-x86_64.apk`.
  `SHA256SUMS.txt` lists all three. The updater picks the first supported ABI in Android's preferred order
  and requires the checksum for that exact filename.
- `versionName` is the tag without `v`, and `versionCode` is higher than in every earlier release.
- It is signed with the same key, whose certificate is `UpdateRules.RELEASE_CERT`. Android installs an update
  only over the same signature, so without that key no installed copy can be updated: keep a backup of it.

[CI](../.github/workflows/ci.yml) tests and builds all three ABIs. Release signing uses
`ANDROID_KEYSTORE_B64` (base64 keystore), `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`
and `ANDROID_KEY_PASSWORD`. Without them, the workflow signs with a throwaway key and
adds `-debug` before `.apk`. These builds cannot replace official installs.
