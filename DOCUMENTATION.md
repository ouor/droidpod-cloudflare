# Documentation guidelines

- Document current behavior in English. Update the [relevant guide](README.md#documentation)
  with the change. Replace obsolete text and link to one detailed explanation per topic.
  Before adding a page, check whether an existing section answers the same question.
- Keep release history in Git and [release notes](https://github.com/HyunSeob/droidpod/releases).
  Use `tools/list` and the [latest release](https://github.com/HyunSeob/droidpod/releases/latest)
  instead of copying counts and version numbers.
- Keep prerequisites, exact UI labels, working examples, expected results and safe recovery steps.
  Preserve Android differences and upgrade actions. Distinguish tests from user reports.
  Warn about exposure or data loss before the relevant step. Use fictional data.
- Check links, anchors and examples. Use full URLs in the standalone [agent guide](docs/agent-setup.md).
  Keep pointers at shared anchors. Run `git diff --check` and, for [localized copy](TRANSLATING.md),
  `python3 scripts/check-i18n.py`. Match HTML fallback text to English.
- For MCP changes, follow [API design](docs/development.md#mcp-api-design).
  Keep the [skill](SKILL.md) body identical to [guide.md](tsfunnel/guides/guide.md).
  Put migration examples in [caller docs](docs/tools.md#fix-rejected-calls) and the
  [on-demand resource](tsfunnel/guides/migration.md). The server embeds `tsfunnel/guides/*.md`.
  Run `(cd tsfunnel && go test ./...)` and check the [release choice](docs/development.md#versions-and-releases).
