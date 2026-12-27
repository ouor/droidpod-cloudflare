# Android browser conformance

Use a dedicated, unlocked phone or emulator with a working adb connection, an
installed DroidPod build, a dialer and Android's document picker. Start in
portrait with no open tabs, pending takeover or agent. Leave the phone alone
during the run. Choose a trusted network and allow inbound TCP from the test
device to the computer. The host must be reachable from the device. The managed
browser rejects loopback.

Run from the checkout with Python 3.9+ and Android platform tools.

```sh
python3 -B scripts/browser-conformance/run_conformance.py \
  --serial "$ANDROID_SERIAL" --host "$TEST_HOST" --port "$TEST_PORT" \
  --language 'ko-KR,ko;q=0.9,en-US;q=0.8,en;q=0.7'
```

Set the variables for the test device and computer. Omit the optional
`--language` to check the first language against the device locale
(`persist.sys.locale`, falling back to `ro.product.locale`). A supplied value
checks the full header. Omit `--port` for a free port. The runner starts and
stops two listeners bound to `--host`. A second ephemeral port serves the
cross-origin frame. The host must be a local interface the phone can reach.
For manual checks, run `server.py --host "$TEST_HOST" --port "$TEST_PORT"`
in this directory and open the URL it prints. Stop that server with Ctrl+C.

The runner uses the view hierarchy for native bounds and fixture geometry for
web touches. No fixed screen resolution or language is required. It reads
localized labels from the checkout. The page reports control coordinates,
synthetic input length and document state to a random route in memory.
It accepts no commands and sends no typed values. A temporary Android XML
dump is removed after each read. For short-lived toasts, the runner filters
accessibility events for DroidPod notifications on the device and compares
them to the expected localized label. UI Automator briefly suspends accessibility
services. Allow time for rebinding before running MCP tests.

| Checks | Expected behavior |
| --- | --- |
| 1–4 | Idle focus, blocked text retained, initial load, document, image and fetch languages, explicit fetch override |
| 5–7 | Fixed bottom control, desktop corner touches, Home and root Back preserve the document and form |
| 8–10 | Alert, confirm, prompt, cross-origin frame attribution and repeat suppression |
| 11–13 | Picker cancellation, image and link actions, fullscreen and Back |
| 14–17 | SPA history, popup opener, five-tab discard and Back after restore, popup burst feedback |
| 18–19 | External confirmation, standard, empty, Kakao SDK and ISP intent fallbacks, direct ISP link |
| 20–22 | Blob and data download feedback, CSV download, 16 s progress, Back, address changes, sheets, Stop and cancel Close all |

Exit 0 means all 22 checks passed. The first failed assertion returns 1 with
the number completed. A pre-existing hold stops the run before any page
input. The runner never unlocks, ends a hold, approves an external action,
selects a file, force-stops or clears app data. By default it leaves the
fixture page and a small `droidpod-*.csv` in Downloads for inspection. Use
`--cleanup` to close the sole verified fixture tab and remove that run’s CSV
after success. Start the next run with a cold, idle viewer. Slow-load timeouts
include adb transport and do not measure the 200 ms UI response target.

## Off-screen history over MCP

The solo viewer tests use a native surface. Test the agent's off-screen renderer
separately with an idle managed browser and an authorized MCP client. Start
`server.py` as above and pass its printed base URL, including the trailing
slash, as `args.base`. Call `run` with `target:"browser"` and the contents of
[offscreen-history.ts](offscreen-history.ts) as `code`.

Expect `ok:true` and `result:true`. The script opens five tabs, checks that
the first renderer was discarded, compares Chromium history before and after
wake, goes back and checks forward history after a second wake. On success
or failure, call `release` with `target:"browser"` and the returned `task_id`.
If the response was lost, check `status` for the task before continuing.
Stop the fixture server when done.
