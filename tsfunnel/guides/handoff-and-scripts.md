# Owner handoff and saved scripts

## Invite the owner

For sign-in or a manual step, stop sending inputs. Leave no listener, timer or observer in a page that could watch the owner. Call `request_control` for the correct target.

| Target | Arguments |
| --- | --- |
| Android phone | `{"target":"phone"}` |
| Managed browser | `{"target":"browser","task_id":"task_example","page":"p1"}` using the actual task and page label |

Share the returned `url` privately with the owner. Explain the manual step and which site or app to expect. Never request credentials. The invitation lasts ten minutes. Check `status` and wait while `take_control` is `"pending"` or `owner_control` is true. During takeover only minimal status is available.

- **Phone.** After five minutes without input, control can return automatically even if the owner closed the viewer. Android must confirm an unlocked, unobscured Home screen first.
- **Browser.** The owner must explicitly return control or end the task. Disconnecting or leaving the viewer keeps the hold. Ending closes all tabs and preserves sign-ins. Declining a browser invitation or letting it expire ends the task.
- **Cancellation.** Use `release` for the same target, including `task_id` for the browser, to cancel your own unclaimed invitation. For a browser task, `release` also ends the task, closing agent and site tabs and discarding unsaved edits while keeping owner-opened tabs. Only the owner can return or end a claimed browser task.

## Local browser takeover and return

Watching on the phone is read-only until the owner taps **Take control**. Live off-screen agent tabs keep their document, scripts, form state and history through local takeover and return on DroidPod builds newer than v1.0.0. On v1.0.0 (check `status.update.current`), local takeover and return reload tabs at their URLs and can lose unsaved form edits and history, so ask the owner to save edits first. Scripts already running in a preserved tab can see what the owner types.

For passwords, codes or Android Autofill, direct the owner to **New tab** and have them open the site themselves. All tabs share site data. Native local tabs reopen at their final URLs on return and can lose drafts and history. Ask the owner to save edits first.

After either handoff, check `status` again. Expiry or disconnection never confirms completion. Verify the manual step with a new phone tree or a fresh `page.snapshot()` of the surviving browser page before input, even if the document survived. Check interrupted actions before deciding what remains.

## Manage shared scripts

Every paired client can use saved scripts. Changes take effect immediately for everyone. Review the source and confirm authorization before running, replacing or deleting code.

1. Use `scripts` with `{"action":"list"}` to find names or `{"action":"get","name":"find_label"}` to inspect a script.
2. For `action:"save"`, supply the name, checked TypeScript body and `target` (`phone`, `browser` or `both`). Declare input fields in `args_schema`. Omission means no saved arguments. This example requires one string.

   ```json
   {"action":"save","name":"find_label","target":"phone","args_schema":{"label":{"type":"string"}},"code":"return phone.find(args.label).count"}
   ```

3. Call `run` with `{"name":"find_label","args":{"label":"Search"}}`. An optional `target` must match the saved target. Include `task_id` when continuing browser work. Every save and run requires a successful typecheck.
4. To remove the script, use `scripts` with `{"action":"delete","name":"find_label"}`.

On `legacy_script`, use `scripts` with `action:"get"` to read the original source. Rewrite it with namespaced TypeScript methods, review the target and arguments, then explicitly `save` the checked version before running it.
