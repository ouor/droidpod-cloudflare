# Update to a new upstream release

How to bring a new [DroidPod release](https://github.com/HyunSeob/droidpod/releases) into this fork.
The app shows a notice when there is one. It cannot install it, because the package name and the
signature differ.

`vOLD` is the release this fork is on (`git describe --tags --abbrev=0 --match 'v*'`), and `vNEW` the one
to update to.

## 1. Merge

Start with a clean working tree, on a branch of its own:

```bash
git remote add upstream https://github.com/HyunSeob/droidpod   # once
git fetch upstream --tags
git switch -c update/vNEW
git merge --no-commit --no-ff vNEW
```

Merge the tag, not `upstream/main`, which may hold changes that are not released yet. Until the merge is
committed, `git merge --abort` undoes it.

## 2. Resolve conflicts

Most releases should merge by themselves. If one does not, take upstream's version of the file and put
the fork's line back in. The [list of hooks](cloudflare.md#where-the-fork-touches-upstream) says what
belongs in each file.

| File | What to do |
| --- | --- |
| `tsfunnel/go.mod`, `go.sum` | Take upstream's, then run the commands below |
| `android-app/build.gradle` | Take upstream's, then add the last line, which applies `cloudflare/cloudflare.gradle` |
| `contract/events.txt` | Keep the lines of both sides |
| `README.md`, `AGENTS.md` | Take upstream's, then add the fork's paragraph |
| `.github/workflows/*` | Always remove them, also new ones: `git rm -r -f --ignore-unmatch .github/workflows` |
| `test-robolectric/golden/*` | Always upstream's. The fork does not change them |

```bash
cd tsfunnel
git checkout --theirs go.mod go.sum
git show HEAD:tsfunnel/go.mod | grep -E 'cloudflare/cloudflared|quic-go'
go get github.com/cloudflare/cloudflared@<the version shown>
go mod edit -replace <the quic-go replacement shown>
go mod tidy
```

## 3. Look for what Git does not report

A merge without conflicts can still be wrong. First run the check. It fails if a hook, a translation or a
replaced text is missing:

```bash
python3 scripts/check-cloudflare.py -v
```

`-v` also lists the texts that name Tailscale. Replace a new one in `android-app/cloudflare/overrides` if
it can appear in this app.

Then read these differences:

```bash
git diff vOLD vNEW -- tsfunnel/main.go
git diff vOLD vNEW -- tsfunnel android-app/src contract | grep -E '^\+' | grep -iE 'tailscale|\.ts\.net|tailnet|me\.hyunseob'
git diff vOLD vNEW -- android-app/AndroidManifest.xml .github
git diff vOLD vNEW -- android-app/src/me/hyunseob/droidpod/TsSupervisor.java tsfunnel/netstate.go tsfunnel/control.go
```

- **`main.go` below `if cloudflareOnly`** never runs here. If upstream adds something there that every
  connection needs, such as a new field of `app`, add it to `serveCloudflare` in `tsfunnel/cloudflare.go`.
- **A new `.ts.net` or Tailscale check** has to accept the public hostname too (`publicHostname`).
- **A package name written out** as `me.hyunseob.droidpod` is wrong in this app. DroidPod uses it to hide
  its own screens from clients. Use `BridgeService.PACKAGE`.
- **A new event** that reports Tailscale's state never comes. Decide what the tunnel should send instead.
- **An answer the app waits for.** `TsSupervisor` sends the network state again until `/control/network`
  answers `rebound`, which upstream's code below `if cloudflareOnly` sets up. `acceptNetworkUpdates` in
  `tsfunnel/cloudflare.go` does it for the tunnel. Look for more of these in the diff of `TsSupervisor.java`.
- **A component with `android:process`** must have a name that starts with a colon. Any other makes
  `CloudflareTunnel.appId()` return the wrong name. The check script fails on it.
- **A new language** needs its texts in `android-app/cloudflare/res` and `overrides`. The check script
  names the folder.

## 4. Build and test

On Windows, in Git Bash. This needs an OpenJDK 25 or newer (`TEST_JDK`), and the first build downloads the
browser engine (about 135 MB):

```bash
scripts/windows.sh build
scripts/windows.sh test vNEW
```

The first command writes the signed APK to `android-app/build/droidpod.apk` and fails if the certificate
is not the owner's. The second runs all tests on this fork and on unchanged `vNEW`, one after the other.
Some of upstream's tests fail on Windows by themselves, so look at **Fails only here**.

A screen test in that list may be a matter of timing: on Windows the tests cannot start `tsfunnel`, and
the failed start can land in any of them. The log then shows `funnelReady: true -> false` or
`CreateProcess error=193` as the first difference, or that a button is missing. Run the tests again. A
test that fails each time is a real problem. The same test can also fail in both for different reasons, so
compare the reasons in `app.log` and `upstream.log`.

On macOS or Linux, run the tests in [AGENTS.md](../AGENTS.md#build-commands),
`./android-app/cloudflare/test.sh` and `./scripts/build-signed.sh`.

## 5. Try it on the phone

```bash
adb install -r android-app/build/droidpod.apk
```

`-r` keeps the token, the paired clients and the permissions. If Android refuses the APK, do not
uninstall the app, which deletes all of that. Find out why the signature or the version differs.

1. The home screen says that the tunnel is live, and `https://<hostname>/health` answers `{"ok":true,…}`.
2. A client that was paired before can still call `phone_status`.
3. With DroidPod itself on the screen, `phone_get_tree` does not contain the pairing code, and
   `phone_screenshot` is refused with `protected_ui`.
4. The tunnel comes back after switching between Wi-Fi and mobile data.
5. Try what is new in the release.

## 6. Commit and push

This fork runs no GitHub Actions, so nothing that starts them may be pushed. The first command must print
nothing, and `check-cloudflare.py` fails if it would:

```bash
git ls-files .github/workflows
git commit
git push origin update/vNEW
```

> [!WARNING]
> Do not push upstream's tags (`git push --tags`). They point to commits that still have
> upstream's workflows, and a `v*` tag starts `release.yml`.

If the update taught you something, add it to this page.

## Update cloudflared

This is separate from upstream's releases, so do it in its own commit. Cloudflare supports a version of
cloudflared for about a year.

```bash
cd tsfunnel
go get github.com/cloudflare/cloudflared@<commit of the release>
go mod tidy
go test ./internal/cloudflare
```

Compare the `replace` lines with those in cloudflared's own `go.mod`, and put the new version in
[cloudflare.md](cloudflare.md#how-it-works). Its packages are not a stable interface: if the build
fails, only `tsfunnel/internal/cloudflare/tunnel.go` should need a change.
