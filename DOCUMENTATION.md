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
  Keep the [skill](SKILL.md) at the repository root for existing installers. Keep its
  quick start and routing table usable without local files. Edit the topic guides in
  [references/](references/). Mirror the skill body without YAML in
  [guide.md](tsfunnel/guides/guide.md) and copy each reference verbatim to
  `tsfunnel/guides/` under the same name. Only the embedded copies ship in the APK.
- Register each topic once in [mcp_resources.go](tsfunnel/mcp_resources.go) for both
  `help` and `resources/read`. Keep the [caller guide](docs/tools.md#workflow-guides)
  and [contract fixtures](contract/README.md) in sync. Put tool migration examples in
  [caller docs](docs/tools.md#fix-rejected-calls) and the [appendix](tsfunnel/guides/migration.md)
  served only with `droidpod://guide`, and keep consent-based 0.x skill refresh instructions in
  [agent-setup.md](docs/agent-setup.md) and [migration.md](tsfunnel/guides/migration.md).
  Run `(cd tsfunnel && go test -count=1 ./...)`
  to check mirrors and routing. Check the [release choice](docs/development.md#versions-and-releases).
