## Input migration

DroidPod 1.0 replaces the entire 0.x catalog. A `legacy_tool` response means nothing ran. Refresh `tools/list` and call `help`. Do not replay the old payload. If the client has a local 0.x `droidpod/SKILL.md`, ask the owner before replacing it with the [current 1.0 skill](https://raw.githubusercontent.com/HyunSeob/droidpod/main/SKILL.md). Updating the phone leaves the local copy unchanged.

| Old call | Replacement |
| --- | --- |
| `phone_status`, `phone_update`, `phone_files` | `status`, `update`, `files` |
| `phone_screenshot`, `phone_request_control`, `phone_release` | `screenshot`, `request_control`, `release` with `target:"phone"` |
| `phone_script` or `phone_run_script` | `run` with `code` and `target` or a saved `name` |
| `phone_scripts` | `scripts` for list, get, save and delete |
| `phone_get_tree` or `phone_click` | `run` with `target:"phone"` and `return phone.read()` or `return phone.click("Send")` |
| `phone_list_apps` or `phone_notifications` | `return phone.apps()` or `return phone.notifications()` in a phone run |

Use `phone.notificationAction({action_key:args.key})` in a phone run for the former `phone_notification_action`. Read the current button with `phone.notifications()` first.

Other phone inputs use camelCase methods such as `phone.openApp`, `phone.globalAction` and `phone.replyNotification`. Get the exact signature from `help`. Collect images separately with `screenshot`. Remove old bare function calls. Omit unused options and never supply `undefined` as a selector. Use positive `timeout_ms` for a run deadline.

A `legacy_script` stays readable through `scripts`. Get the original source, rewrite and review it, then explicitly save the checked version with its target and argument fields. For a required string named `label` use `"args_schema":{"label":{"type":"string"}}`. An omitted schema means no saved arguments. Pairing and refresh grant all tools. Omit old scope selectors and script approval IDs.
