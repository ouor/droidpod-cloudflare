# Files, updates and connection diagnostics

## Transfer Android files

Use `files` for authorized transfers. It needs no screen lease. Browser uploads and downloads are unavailable to agents.

| Direction | Up to 700 KiB of raw data | Up to 8 MiB over OAuth-protected HTTPS |
| --- | --- | --- |
| To the phone | `action:"write"` with `filename`, `mime_type`, `destination`, `data_base64` and `operation_id` | `POST /files` with raw bytes or multipart field `file`, then `files` with `action:"copy"` |
| From the phone | `action:"get"` with `file_id` returns Base64 | `GET /files/{id}` returns the bytes |

- Share Inbox items stay readable by every paired client for up to 24 hours, unlike client-bound upload and screenshot handles. Explain that before asking the owner to share an item to **DroidPod Inbox** and confirm. Call `files` with `{"action":"list","location":"inbox"}` and select the intended item. Use `get` with `encoding:"metadata"` to check the size and download path without returning file bytes.
- For a screenshot or upload, use the same client’s short-lived `file_id` as `source`. Check active handles with `{"action":"list","location":"handles"}`. Replace `file_example` below with that ID. Copy JPEG, PNG or WebP to `gallery`. The `downloads` destination also accepts PDF, TXT and CSV.

```json
{"action":"copy","source":"file_example","destination":"downloads","operation_id":"report-001"}
```

Use a unique `operation_id` for each write or copy. It is required for writes. Reuse it only for an identical retry from the same client. Check the returned path and `verified` flag. Retry records are bounded and lost on restart, so check for an existing file after an interruption.

## Update between tasks

Check `status.update`, including `current`, `state` and `blocked_by`. Finish and release current work. With authorization call `update` with no arguments. DroidPod checks the latest official release and starts a verified update if available.

- For `update_permission_missing`, ask the owner to tap **Settings → Updates → Allow** on the phone and grant Android’s permission. Respect `update_agents_off`.
- On Android 9–11, `waiting_for_confirmation` requires confirmation on the phone. The connection may drop before the confirmation returns.
- Allow about a minute for restart. Reconnect and check `status.update.current` and `error_code`. Never blindly repeat the update or confirmation.

## Connection diagnostics

1. Leave pairing and the Tailscale node intact. Before restarting, ask the owner to open **Settings → Network → Connection diagnostics** in DroidPod.
2. Retry `status` once and note the UTC attempt time. For Public Funnel, ask the owner to run **Check Public Funnel** if available. This checks reachability from the phone. **Partial Funnel outage** means some Tailscale ingress servers failed while the phone answered through others: retry later instead of restarting or pairing again. For Tailnet Only, verify the phone and calling environment are connected to the tailnet. Keep it private.
3. Compare the last request in the report with the attempt time. Ask the owner to review the report, tap **Copy diagnostics** and share only the details they choose. Never share credentials, raw logs or screenshots of DroidPod.
