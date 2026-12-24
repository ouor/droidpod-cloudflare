# DroidPod `phone_script` API Reference

`phone_script` (and saved `phone_run_script`) runs synchronous JavaScript (ES5.1 and most of ES6, no `async`/`await`, no network/file/timer access) in one call. Top-level `return` sets `result`.

Limits: code <= 32 KiB, 200 log lines (16 KiB), 100 outputs (256 KiB total), `sleep` <= 5000 ms per call.

## Run duration and progress

Both run tools accept an optional positive integer `timeout_ms` for the whole run. Omit it to run without a script deadline. There is no limit on input attempts or delivered inputs. Individual phone calls still time out. The script holds the screen lease during execution and stops if its request is cancelled. The owner can stop current scripts in Settings → Scripts without changing policy.

Give every loop a way to finish. For example, select only unchecked items, verify each change, and stop if the remaining count fails to decrease on a fixed list. On a retry, inspect the current state and skip completed work. Never repeat an input with an unknown outcome without checking its effect.

## Options and migration

Use the corresponding tool's `inputSchema` for phone options, including nested
selectors. Omit optional keys to use defaults. Replace `wait("Ready", null)`
with `wait("Ready")` and `read({max_nodes:500})` with `read({max_nodes:300})`.
Extra arguments, null options and out-of-range values throw `invalid_args`
before that step. Earlier inputs may already have been sent. Check the
screen before retrying. Use `type("")` to clear a field, `hold_ms:0` to drag
immediately and `return_tree:false` to skip the tree.

- Pass plain objects with enumerable data properties, including for nested
  selectors and `readField`. Replace `scroll(new Map([["direction","up"]]))`
  with `scroll({direction:"up"})`. Read a getter into a local value first.
- Omit optional settings such as `settle` when unused. An undefined value
  for `settle` still uses the default. Explicit `undefined` for a target,
  coordinate space, direction, match or stop condition fails the step.
  If a required ID is missing, stop before clicking. Dropping `res_id` from
  a selector could click a different button.
- Use `within:"#list"` for the ID `list`. The first `#` is a prefix and
  `within:"##list"` looks for the literal ID `#list`.

```js
const id = args.buttonId;
if (typeof id !== "string" || !id.trim()) throw Error("Missing buttonId");
click({text: "Next", res_id: id});
```

For both run tools, remove `timeout_ms:null` or set an integer from 1 to
9223372036854. The optional `args` object defaults to `{}`. Data such as
`{"args":{"row":null}}` stays intact. `wait`, `openApp` and `openUrl`
accept 0–10000 ms, with zero requesting an immediate check. `openUrl` needs
`wait_package` for a timeout. Use `scroll`'s `max_scrolls` and `exact` with
`until_text`, and `readList`'s `exact` with `stop_on_text`.

## Globals

| Function / Global | Signature | Defaults & Notes |
| --- | --- | --- |
| `status()` | `status()` | Same as `phone_status` (includes `screen_lease`, `scripts`, `resources`). |
| `read(opts)` | `read({format?, only_interactive?, max_nodes?, settle?})` | Calls `get_tree` defaulting to `format:"json"` and returns the **unwrapped** `screen` object with `nodes[]` (`node_id`, `class`, `enabled` always boolean, `checked` boolean when checkable, optional flags/text/desc/hint/res_id, `bounds`). Folds labels inside a clickable row into that row's `text` (`"a \| b"`). Pass `{format:"compact"}` for line-per-node `tree`. |
| `find(sel, opts)` | `find("text" \| selector, {editable?, clickable?, within?, index?, max?, settle?})` | Read-only `{package, count, matches:[{node_id, text, desc, hint, res_id, class, bounds, clickable, editable, enabled, checked?, password?}]}`. Reports each node's **own** unfolded `text`/`desc` (unlike `read()`'s folded row text), always-boolean `enabled`, `checked` boolean when checkable (omitted otherwise), and effective `clickable` (node or clickable ancestor). `max`: 1–200 (default 50). On an unchanged screen, earlier `node_id`s stay valid. Does not accept a numeric `node_id`. |
| `readField(sel, opts)` | `readField(sel, {take?, regex?, flags?, index?})` | Reads `take` (`text`, `desc`, `hint`, `res_id`, `class`; default `text \|\| desc`) from match `index` (default 0). `flags` requires a valid JS `regex`. With `regex`, returns capture group 1 or group 0 (or `null` if regex fails). Throws `no_match` when no node matches; `invalid_args` on unknown options or invalid `take`. |
| `click(target, opts)` | `click("text" \| nodeId \| selector \| {target} \| coords, opts)` | One targeting mode only (`node_id` OR top-level selector OR `target` selector alias compatible with `type()` OR `{x, y}`). Do not mix `target` with top-level selector keys. Accepts `long_click` or `double_click` (not both), `coord_space`, `screenshot_id`, `return_tree` (default `true`), `settle` (`"normal"\|"fast"\|"none"`). `return_screenshot:true` is rejected inside scripts. |
| `type(text\|opts, opts)` | `type("text", opts)` or `type({text?, node_id?, target?, append?, ime_fallback?, submit?, return_tree?, settle?})` | Put selector keys inside `target: {...}`, never at top level. Do not combine `node_id` and `target`. Replaces text unless `append:true`. |
| `scroll(dir\|opts, opts)` | `scroll("down" \| opts, opts)` | Directional (`direction`, `node_id`, `until_text`, `exact`, `max_scrolls`) OR coordinate swipe (`x1, y1, x2, y2`, `duration_ms`, `coord_space`, `screenshot_id`). Supports `return_tree`, `settle`. Do not mix modes. |
| `drag(opts)` | `drag({from_node_id\|from\|x1/y1, to_node_id\|to\|x2/y2, hold_ms?, duration_ms?, coord_space?, screenshot_id?, return_tree?, settle?})` | Default `hold_ms:500` (long-press drag); `0` for immediate drags. `return_screenshot:true` is rejected inside scripts. |
| `pinch(scale\|opts, opts)` | `pinch(2.0, {node_id\|center_x/center_y?, duration_ms?, coord_space?, screenshot_id?, return_tree?, settle?})` | `scale` 0.1–10.0 (`!= 1.0`). `return_screenshot:true` is rejected inside scripts. |
| `key(name, opts)` | `key("backspace", {repeat?, return_tree?, settle?})` | Special keys (`repeat` 1–20; `select_all` cannot repeat). Android 9–10 supports only `backspace`. Android 11–12 adds one `enter` if the field offers `ACTION_IME_ENTER`. |
| `wait(text\|sel, opts)` | `wait("text" \| selector, {timeout_ms?, exact?, editable?, clickable?, text_gone?, package?, return_tree?, settle?})` | Defaults to `return_tree: false` (unlike MCP `phone_wait`'s `true`). **Throws `wait_timeout`** if the condition does not hold within `timeout_ms` (default 5000, max 10000). When `editable` is omitted, plain text ignores input fields unless `hint`/`res_id`/`class` is given; `editable:true` matches fields and `editable:false` excludes them. `text_gone` is always an independent whole-screen non-input check. |
| `globalAction(name, opts)` | `globalAction("back"\|"home"\|"recents"\|"notifications"\|"quick_settings"\|"dismiss_notifications"\|"wake"\|"lock", {return_tree?, settle?})` | Same as `phone_global_action`. |
| `openApp(app, opts)` | `openApp("Chrome", {timeout_ms?, return_tree?, settle?})` | Same as `phone_open_app`: `launched` reports whether the app reached the foreground before settling (`timeout_ms` default 8000, max 10000). |
| `openUrl(url, opts)` | `openUrl("https://...", {allow_deep_link?, wait_package?, timeout_ms?, return_tree?, settle?})` | Same as `phone_open_url`. Pass `wait_package` to get `launched`, which checks the foreground after any settling. Otherwise `launched` is omitted. Refuses DroidPod's own host (`protected_ui`). |
| `apps(query)` | `apps("maps")` or `apps({query:"maps"})` | Same as `phone_list_apps`. |
| `notifications(opts)` | `notifications({package_filter?, limit?, only_replyable?})` | Same as `phone_notifications`. `opts` must be an object when passed. |
| `notificationAction(opts)` | `notificationAction({action_key})` | Send an authorized button from an active item's `actions[]` once. Verify app, message and title. Requires control, accessibility and an unlocked, lit screen. May open an app. Check the result in the app before using a fresh key. |
| `replyNotification(opts)` | `replyNotification({reply_key, message, operation_id?, allow_duplicate?})` | Same as `phone_reply_notification`. |
| `readList(opts)` | `readList({direction?, max_scrolls?, max_items?, within?, item_res_id?, stop_on_text?, exact?, stop_regex?, group_selector?, return_tree?, settle?})` | Same as `phone_read_list` (`return_tree` defaults to `false`). |
| `sleep(ms)` | `sleep(500)` | Takes an integer from 0 to 5000 ms. Timeout, pause and revocation interrupt sleep. |
| `log(...)` / `console.log(...)` | `log("msg", obj)` | Appends formatted lines to `logs`. |
| `output(key, value)` | `output("total", 12000)` | Stores JSON value in `outputs[key]`; preserved even if a later step fails. |
| `args` | `args.query` | Deeply frozen copy of the call's `args` object. |

## Selectors & Validation

- Selector object: `{text, desc, hint, text_regex, res_id, class, editable, clickable, within, index}`.
- `editable` and `clickable` are optional boolean filters where explicit `false` is distinct from omission (`null`, `undefined`, or non-boolean throws `invalid_args`; `type()` rejects `target.editable: false`). `clickable` uses the same effective clickability as `find()`: `true` if the node itself is clickable or belongs to a clickable ancestor control (not crossing a scrolling container or a container covering most of the screen), `false` otherwise.
- `within` is a string (`"Row label"` or `"#res_id"`) or `{text, desc, hint, text_regex, res_id, class, editable, clickable}`.
- `click()` accepts selector keys either at the top level or under `target: {...}` (compatible with `type()`), but mixing `target` with top-level selector keys, `node_id`, or `x`/`y` throws `invalid_args`.
- `read()` vs `find()` node shape:
  - `enabled`: always boolean in both. `checked`: boolean on checkable nodes only (omitted otherwise) in both.
  - `editable` / `clickable`: in `read()`, included only when `true` (and `clickable` is the node's own flag — do not pass `node.editable`/`node.clickable` directly into selectors without `Boolean(...)`, since explicit `undefined` is rejected); in `find()`, both are always boolean (`clickable` includes clickable ancestors).
  - `text`: `read()` folds non-interactive labels under a clickable row into `"a | b"` (omitted when empty), whereas `find()` returns each matched node's own unfolded `text`/`desc` (`""` when empty).
  - Returning a very dense 300-node `read()` object directly can hit the script export entry cap (`result_truncated: true`, `result: null`); return only the fields you need.
- Unknown keys, non-object options, or conflicting modes throw `invalid_args` (`not_sent`) before reaching the phone.
- Screenshots cannot be taken inside a script; take them with `phone_screenshot` or `return_screenshot:true` on `phone_click`/`phone_drag`/`phone_pinch` outside, then pass `coord_space:"screenshot"` and `screenshot_id` to `click()`/`scroll()`/`drag()`/`pinch()`.

## Errors: Catchable vs Fatal

- **Catchable (`try`/`catch`):** `no_match`, `ambiguous_selector`, `wait_timeout`, `invalid_args`, `invalid_regex`, `stale_node`, `not_editable`, `not_scrollable`, `node_disabled`, `no_focused_field`, `reached_end`, `obscured`, `out_of_bounds`, `stale_screenshot`, `notification_changed`, `notification_gone`, `duplicate_suspected`, `app_not_found`, `ambiguous_app`.
  - Thrown `Error` properties: `e.code`, `e.call`, `e.outcome` (for inputs), `e.hint`, `e.result`.
- **Fatal (aborts immediately; cannot be caught):** `script_timeout`, `script_interrupted`, `script_memory_limit`, `request_cancelled`, `paused`, `server_paused`, `revoked`, `insufficient_scope`, `blocked_app`, `protected_ui`, `device_locked`, `script_policy_blocked`, and any step with `outcome: "unknown"`.

## Result Shape & Approval Flow

```json
{
  "ok": true,
  "outcome": "sent | not_sent | unknown",
  "result": "...",
  "outputs": {},
  "logs": [],
  "calls": 4,
  "mutating_calls": 2,
  "duration_ms": 1420,
  "error_code": "optional",
  "error": "optional",
  "failed_call": "optional",
  "screen_summary": "optional compact tree on uncaught step/script error"
}
```

- `outcome` reflects **inputs only**: a successful read-only script returns `ok: true, outcome: "not_sent"`.
- On `outcome: "unknown"`, inspect the screen or `phone_status.last_actions` before re-running.
- Under `saved_only` (or for unapproved/disabled saved scripts, or `phone_scripts` `save`/`delete`), DroidPod returns `script_policy_blocked` / `script_not_approved` / `script_disabled` with `approval_url` and `approval_id`. Share `approval_url` with the user and retry the exact same call with `approval_id`. If policy is `off`, no `approval_url` is returned; only the user can change the policy in the DroidPod app.

## Example

```js
openApp("Shop");
wait({text: "Cart"});
try { click("Dismiss", {return_tree: false}); } catch (e) {}
type({text: args.coupon, target: {hint: "Coupon code"}, submit: true});
var total = readField({res_id: "total"}, {regex: "([0-9,]+) won"});
output("total", total);
var items = readList({item_res_id: "row", max_scrolls: 5}).items;
return {total: total, count: items.length, screen: read({max_nodes: 40})};
```
