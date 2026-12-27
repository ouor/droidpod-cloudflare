# Managed browser

Check `status.browser.available`. If false, inspect `status.browser.reason`. All paired clients share site data and signed-in sessions. Only the originating client can continue a live task.

## Start and resume a task

Start with `run` and omit `task_id` for a new task.

```json
{"target":"browser","code":"return browser.open(args.url, {mode:'desktop'}).snapshot()","args":{"url":"https://example.org"}}
```

`browser.open` defaults to `mode:"mobile"` (390 × 844). Use `mode:"desktop"` for 1440 × 900. Keep the returned `task_id` for every continuation. Each run needs a fresh page handle.

- Use `browser.tabs()` for labels and openers. Resolve a known label with `const page = browser.page("p1")`. An action’s `popups` lists newly opened tabs. Check the tab list for delayed popups. The original handle stays bound to its tab.
- `page.goto(args.url)` returns the final URL and title after redirects. On `navigation_failed` inspect the tab before choosing a destination. Sleeping tabs can reload and lose unsaved state.
- Use `target:"both"` only when authorized for both targets. A mixed run reserves the browser first. A phone lease conflict can occur after a successful browser action.

## Read and interact

Use `page.snapshot()` for the current URL, title, nodes and refs. Check `truncated`. Choose a current ref like `"@5"`, an exact `{role,name}` pair or a unique `{css}` selector. On `stale_ref` or `ambiguous_selector`, take a fresh snapshot and select one match.

| Task | Example |
| --- | --- |
| Click once and inspect popup labels | `return page.click("@5").popups` |
| Type into one field | `page.type("weather", {target:{css:"#query"}})` |
| Press Enter in the focused field | `page.press("Enter")` or use `submit:true` while typing |
| Scroll and wait for a result | `page.scroll("down")` then `page.wait({css:"#results"})` |
| Switch layout or navigate | `page.resize("mobile")`, `page.back()` or `page.reload()`, then snapshot again |
| Close a tab | Use `page.close()` on an agent tab. Owner-opened tabs are protected. |

For an image call `screenshot` with `target:"browser"`, the current `task_id` and `page` label. Use page selectors for input. Browser images have no Android coordinate mapping.

## Protect clipboard and owner data

With permission, `page.paste({css:"#note"})` focuses one editor and inserts a single Android text clip up to 64 KiB without submitting. Omit the selector for the current selection. Use `phone.key("paste")` for the focused Android editor in a phone run. Both can briefly take phone focus. Sensitive App Guard blocks marked clips and sensitive destinations by default. The receipt omits the clip, but the destination can read it.

Reserve `page.evaluate` and `page.cdp` for tasks other methods cannot handle. Both count as inputs. Never read passwords, codes or cookies. DevTools can reach cookies across the shared profile. Never leave a listener, timer or observer in a page before `request_control`. It could watch the owner during takeover. Direct the owner to **New tab** for credentials.

## Recover and finish

On `task_lost` or a lost opening response, check `status` for a surviving task. Inspect tabs and snapshot again before acting. Never replay a click to recover a missing receipt. Start over only if the task is gone and work remains.

Call `release` with `target:"browser"` and `task_id` when done. Site data persists. Retained owner tabs stay private and block a new browser task until closed. Ready tasks expire after ten idle minutes. Running scripts, pending handoffs and owner holds suspend idle expiry.
