[DroidPod](../README.md) / [Documentation](../README.md#documentation)

# Write and run scripts

Use `phone_script` to run several phone operations in one MCP call. Use
`phone_scripts` to manage saved code and `phone_run_script` to run it by name.
The phone runs synchronous JavaScript in a sandbox without network, file,
timer or module access. Top-level `return` sets the result.

## Try a read-only script

Send these arguments to `phone_script` on an unlocked phone with Accessibility connected.

```json
{"code":"return find(args.label).count","args":{"label":"Settings"},"timeout_ms":5000}
```

Check `ok` first. A result of `0` means no match on this screen. A read-only
run can succeed with `outcome: "not_sent"` because it sent no inputs.

## Combine steps

Use the [JavaScript function reference](../tsfunnel/guides/script-api.md#globals)
or request `droidpod://script-api` through `resources/read`. Inspect the target
app first and substitute its actual labels and resource IDs in this example.

```js
openApp("Shop");
wait({text: "Cart"});
click({text: "Cart"});
var total = readField({res_id: "total"}, {regex: "([0-9,]+) won"});
var items = readList({item_res_id: "row", max_scrolls: 5}).items;
return {total: total, count: items.length};
```

## Timeouts and recovery

Both run tools accept `timeout_ms` from 1 to 9223372036854 (integer).
Omit it for no script deadline. There is no input quota. `mutating_calls`
excludes `not_sent` inputs. Individual phone calls still time out. Keep the
request open. Scripts hold the screen lease. Read-only tokens reject inputs
with `insufficient_scope`.

Stop loops on completion or stalled progress. Catch optional errors like
`no_match`. Guard failures, `unknown`, cancellation, deadline expiry (`script_timeout`)
and **Stop all running scripts** (`script_interrupted`) abort even inside `try`.
Prior inputs may have landed. Check [outcomes](tools.md#the-outcome-contract)
and the screen, then skip completed work. Earlier [outputs](../tsfunnel/guides/script-api.md#result-shape--approval-flow)
survive failure.

## Saved scripts and approvals

Use `phone_scripts` to save up to 100 scripts (32 KiB each, names matching
`^[a-z0-9][a-z0-9_-]{0,63}$`). Pass `name` and `args` to `phone_run_script`.
Only the owner sets policy in **Settings → Scripts** or on a pending approval page.

| Policy | One-off `phone_script` | Saved scripts | Save / delete |
| --- | --- | --- | --- |
| `off` | Refused, no approval possible | Refused, no approval possible | Refused, no approval possible |
| `saved_only` | Needs approval each time | Approved and enabled ones run | Needs approval |
| `run_approve_save` (default) | Runs | Approved and enabled ones run | Needs approval |
| `full` | Runs | Enabled ones run | Allowed |

On `script_policy_blocked` or `script_not_approved` with `approval_url`, share the
link with the owner. After approval retry the same code or name and `args` with
`approval_id`. Requests expire in five minutes. The owner can allow once, approve
and save, grant full access for 15 or 60 minutes, change policy or deny.

One-time approval binds client, code and arguments. `busy` preserves it.
Changing a saved script during review causes `script_changed`. Under `off`,
only `list` and `get` work. No approval link, prior approval or temporary grant
enables execution. The owner can change the policy in **Settings → Scripts**.

Revocation stops that client’s scripts (`revoked`) and remaining batch calls
(JSON-RPC `-32001`).
