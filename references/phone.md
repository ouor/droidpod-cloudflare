# Android phone and notifications

Use `run` with `target:"phone"` for the methods below. Call `screenshot`, `status` and `release` separately.

## When the phone screen is reserved

A run acquires the phone lease at the first step that needs the screen, including a screen read or a notification button. `phone.apps()` and `phone.notifications()` can run while another client holds the screen. They leave an existing lease in place.

On Android 12 or later, `phone.replyNotification()` also works without a lease. DroidPod excludes replies that directly launch an Activity. Android 9–11 still require a lease for replies. If a later screen step returns `busy`, check `outcome` and retry only unfinished work. A reply may already have been sent.

## Reach the right app

- Resolve the name or package with `phone.apps("Notes")`. Use `phone.openApp("Notes")`. With Accessibility connected, check both `launched` and the final `screen`. Another app may have taken focus.
- `phone.openUrl(args.url, {wait_package:args.package})` uses the installed Android handler. For redirects, supply the final app’s package. Omit the options if any handler is acceptable. Only `wait_package` enables the foreground check and its `timeout_ms`.
- `phone.globalAction("wake")` and both open methods can dismiss a lock screen when Android requires no credential. If `credential_required` is true, ask the owner to unlock locally. Use `phone.back()` to go back. Lock with `phone.globalAction("lock")` only on request.

## Read, act and verify

Use `phone.read()` for a JSON tree or inspect an input’s returned `screen`. Prefer one unique text, hint, description or resource ID. All supplied selector fields must match. Narrow repeated labels with `within`.

```ts
phone.wait({res_id:"folders"})
return phone.click({text:"Open", within:"Recipes"})
```

- For a long preview, call `phone.readText(1003)` with the current node ID to include folded row labels, or `phone.readText({res_id:"body"}, {max_text_len:8192})` for one node's own text. Selectors use the first best match unless you set `index`. Choose `take` from `text` (default), `desc` or `hint`. Check `{text, truncated}` before reporting the result. The limit is 4000 Unicode code points by default, adjustable from 1 to 8192.
- On `ambiguous_selector` inspect candidates with `phone.find`. A new tree invalidates old node IDs. On `stale_node` resolve the target again from a fresh tree.
- Inputs normally wait for a settled tree. Use `settle:"fast"` for a shorter wait or `settle:"none"` to skip it. On intermediate inputs, `return_tree:false` skips the tree and settling unless you set `settle` explicitly.
- Prefer `phone.wait("Ready")` for a known change. Zero `timeout_ms` checks once. On `wait_timeout` inspect the current app. For lists, `phone.readList({within:"#results", max_scrolls:3})` scrolls and merges rows. Zero scrolls reads the visible page. Check `stopped_by`, `reached_end` and `truncated` before reporting a complete list.
- Use `phone.output("count", count)` for intermediate results that should survive ordinary failures. Keep `phone.log("step complete")` brief and free of private data. Both appear in the run response.

## Type and paste

`phone.type("Hello", {target:{hint:"Message"}})` replaces the field. Use `append:true` to add text or `submit:true` to request an editor action. Check `value_matches` and `submit_sent`. Android 9–10 can edit but cannot submit this way. Verify the draft before using the app’s button. Never repeat an uncertain append or submission.

On Android 13+, if no editable field appears in the tree, tap the intended ordinary editor and verify the app, field and keyboard. Try `phone.type("Hello", {ime_fallback:true})` without a target. The direct method reports `ime_direct`. If verification fails, inspect the field before doing more.

Use `phone.key("backspace")` or `phone.key("paste")` in a focused editor. Check `help` for version limits on other keys. Use `phone.clipboard` only on request. Reading can briefly change focus. Writing replaces the clipboard without taking focus. Only writes work on DroidPod’s main screen.

## Capture a canvas

1. On Android 9–10 check `status.screenshot_consent`. If `not_granted`, ask the owner to enable screenshots. Call `screenshot` with `{"target":"phone","grid":true}`.
2. Read image pixels from the JPEG’s top left. For a centered zoom supply `center_x`, `center_y` and `zoom` together. For a rectangle use `crop` with `x`, `y`, `width` and `height` instead.
3. For image pixels include `coord_space:"screenshot"` and the latest `screenshot_id` at the top level for zoom or gestures, or inside `crop`. After each capture use the new image and ID. Recheck the position before tapping. On `stale_screenshot` capture again.
4. To keep the JPEG, pass its separate `file_id` as `source` to `files` with `action:"copy"` and `destination:"gallery"` before it expires.

For a single coordinate tap, `raw:true` skips the covering window check. If a floating control disappears or passes touches through, the app underneath may receive the tap. Use `phone.click({x:90,y:130,raw:true})` only when that risk is acceptable. Never retry `obscured` automatically with `raw:true`. Verify the effect afterward.

## Reply or use a notification button

Read `phone.notifications()` and verify the app, sender, conversation and message. For a draft, stop before dispatch.

- For an authorized reply, use `phone.replyNotification({reply_key:args.key, message:args.message, operation_id:args.id})`. Use the current `reply_key` and a unique ID. Reuse the ID only for the same retry. On `notification_changed` reread the thread.
- A button can delete content or launch an app. Verify the active post and exact `actions[]` title. From the same client, send its single-use `action_key` with `phone.notificationAction({action_key:args.key})`. This needs Accessibility and an awake, unlocked phone. Verify the effect in the app. A missing key proves nothing about delivery. Never fetch a new key to repeat an uncertain action.

Stop on `protected_ui`, `blocked_app` or `blocked_notification`. On `accessibility_disabled` check `status.issues` and allow Android time to reconnect an unbound service. Check `status.last_actions` after uncertain delivery. If you acquired the screen lease, finish with `release` and `{"target":"phone"}`.
