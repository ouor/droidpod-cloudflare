[DroidPod](../README.md) / [Documentation](../README.md#documentation)

# Write and run scripts

Use `run` for inline or saved synchronous TypeScript. Use `scripts` to manage
saved code. Choose `target:"phone"`, `"browser"` or `"both"` according to
the work the user authorized. The Goja VM has no direct network, file,
timer or module access. Top-level `return` sets the result.

Each run uses a fresh VM and a frozen `args` object. The server type-checks the entire synchronous TypeScript body, up to 32 KiB UTF-8, before a new reservation or input. A `stage:"typecheck"` failure reports `executed:false`, `outcome:"not_sent"`, zero calls and bounded diagnostics with one-based line and column. Fix the source before retrying. A runtime failure may follow earlier successful actions. Inspect the execution counters and observe the target.

## Try a read-only script

Send these arguments to `run` on an unlocked phone with Accessibility connected.

```json
{"target":"phone","code":"return phone.find(args.label).count","args":{"label":"Settings"},"timeout_ms":5000}
```

Check `ok` first. A result of `0` means no match on this screen. A read-only
run can succeed with `outcome: "not_sent"` because it sent no inputs.

## Combine steps

Call `help` with a topic such as `phone.wait`, or read `droidpod://script-api`
through `resources/read`. The server generates the reference from the same
registry as the checked declarations. For a phone run, adapt these labels
and resource IDs to the app on the screen.

```ts
phone.openApp("Shop")
phone.wait({text:"Cart"})
phone.click("Cart")
const total = phone.readField({res_id:"total"}, {regex:"([0-9,]+) won"})
const items = phone.readList({item_res_id:"row", max_scrolls:5}).items
return {total, count:items.length}
```

For [browser tasks](tools.md#browser-tasks), pass the returned `task_id` on
each continuation. Use a current page snapshot before interacting.

## Timeouts and recovery

`run` accepts `timeout_ms` from 1 to 9223372036854 (integer).
Omit it for no script deadline. There is no input quota. `mutating_calls`
excludes `not_sent` inputs. Individual phone calls still time out. Keep the
request open. The first step that needs the phone screen acquires the [screen lease](tools.md#one-client-at-a-time). A browser-only
run uses its task instead.

Stop loops on completion or stalled progress. Catch optional errors like
`no_match`. Guard failures, `unknown`, cancellation, deadline expiry (`script_timeout`)
and **Stop all running scripts** (`script_interrupted`) abort even inside `try`.
Prior inputs may have landed. Check [outcomes](tools.md#the-outcome-contract)
and the screen, then skip completed work. Use `phone.output(key, value)` for intermediate
results that should survive ordinary failures. Revocation stops the client’s
runs and remaining batch calls.

<a id="saved-scripts-and-approvals"></a>

## Saved scripts

Store up to 100 scripts. Names must match `^[a-z0-9][a-z0-9_-]{0,63}$`.
All clients share the store. Review the source and the user’s instructions
before saving, replacing or deleting code.

Use `scripts` with `action:"list"` to find names and `action:"get"` with `name` to read one. To save a checked version, supply `name`, `target`, `code` and optionally `description` and `args_schema`. For example, this saved script takes one required string.

```json
{"action":"save","name":"find_label","target":"phone","args_schema":{"label":{"type":"string"}},"code":"return phone.find(args.label)"}
```

Each field has a `type` of `string`, `number`, `boolean`, `null`, `array` or `object`. Set `optional:true` for an optional field, use `items` for the array element definition and `properties` for nested object fields. An omitted schema means an empty argument object. Call `run` with `{"name":"find_label","args":{"label":"Search"}}`. A named run uses its saved target. If supplied, `target` must match. Delete through `scripts` with `action:"delete"` and `name`.

Existing 0.x JavaScript remains readable. A named run stops with `legacy_script` until the agent rewrites the body with namespaced operations and explicitly saves the TypeScript version. No implicit conversion or execution occurs.
