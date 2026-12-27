# What the two halves agree on

tsfunnel (Go) and the app (Java) are built separately and talk over a local
link. These files write down what each side expects of the other, and both
sides test against them, so a change on one side fails a test until the
other side and the file agree again.

| File | What it lists | Checked by |
| --- | --- | --- |
| `tool-actions.txt` | the public tools followed by internal `phone.method` rows for checking Android input and screen handling | `tsfunnel/contract_test.go`, the app's `ContractTest` |
| [BROWSER_RPC.md](../android-app/BROWSER_RPC.md) | sealed browser actions, receipts and owner handoff | Go recording bridge tests in `tsfunnel/phase2_test.go` |
| `events.txt` | every event line tsfunnel prints for the app, and whether the app acts on it | `tsfunnel/contract_test.go`, the app's `ContractTest` |
| `mcp-initialize.json` | the answer to MCP `initialize`, as a client receives it | `tsfunnel/contract_test.go` |
| `mcp-tools.json` | the answer to MCP `tools/list`: names, descriptions and schemas | `tsfunnel/contract_test.go` |
| `mcp-resources.json` | the answer to MCP `resources/list`: on-demand guide and script API URIs | `tsfunnel/contract_test.go` |

The three MCP responses are recorded output. To record them again after a change
that is meant to be seen by clients:

    cd tsfunnel && CONTRACT_UPDATE=1 go test -run TestMCP ./...

and read the diff before committing it.


`mcp-inputs.json` contains hand-written valid and invalid calls covering all tools and
properties, including mutually exclusive modes. The Go tests vary one value
at a time and check the handler. To check the same examples and boundaries
against the recorded schemas independently, run
`uv run --with jsonschema scripts/check-mcp-schema.py` from the repository root.
The Python validator is a development dependency only.
