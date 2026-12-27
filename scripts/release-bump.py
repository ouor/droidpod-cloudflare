#!/usr/bin/env python3
"""Whether a pull request is a patch or a minor change, and what that makes the
next release.

The author says which, by ticking a box in the pull request:

    check   fails a pull request that changes the app and does not say, or that
            says patch although the tools or permissions have changed
    next    the bump for everything merged since the last release: patch only
            when every pull request says so

docs/development.md ("Versions and releases") says how to choose.
"""

import argparse
import json
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from typing import Callable, Optional

Read = Callable[[str], str]

MANIFEST = "android-app/AndroidManifest.xml"
TOOLS = "contract/mcp-tools.json"
RESOURCES = "contract/mcp-resources.json"
INITIALIZE = "contract/mcp-initialize.json"
ANDROID = "{http://schemas.android.com/apk/res/android}"

# What ends up neither in the APK nor in the registry entry, and is no reason to
# release. Anything not listed counts as shipped, so that a new folder is asked
# about rather than overlooked.
NOT_SHIPPED_RE = re.compile(
    r"^(docs/|contract/|scripts/|(?:plans|references)/[^/]+\.md$|\.[^/]+(/|$)|android-app/test|"
    r"android-app/BROWSER_RPC\.md$|[^/]+\.md$)|_test\.go$|/testdata/"
)
CHOICE_RE = re.compile(r"^\s*[-*]\s*\[([ xX])\]\s*\**\s*(patch|minor)\b", re.IGNORECASE | re.MULTILINE)
VERSION_COMMIT_RE = re.compile(r"^Release DroidPod v\d")

HOW_TO_CHOOSE = """\
Tick one box in the pull request description (edit it; no new commit is needed):

- [ ] Patch: it only fixes, speeds up, translates or rewords what is already there
- [ ] Minor: people can do something new, something that worked may stop working,
      or a default, permission or protection changes. Not sure? Minor.

Examples: docs/development.md, "Versions and releases"."""


def shipped(paths: list[str]) -> list[str]:
    return [p for p in paths if not NOT_SHIPPED_RE.search(p)]


def choice(body: Optional[str]) -> Optional[str]:
    """The box ticked in a pull request, or None when none or both are."""
    text = re.sub(r"<!--.*?-->", "", body or "", flags=re.DOTALL)
    ticked = {kind.lower() for mark, kind in CHOICE_RE.findall(text) if mark != " "}
    return ticked.pop() if len(ticked) == 1 else None


def without_descriptions(schema, names: bool = False):
    """A schema without its prose. Under "properties" the keys are argument
    names, so an argument called "description" stays."""
    if isinstance(schema, dict):
        return {
            k: without_descriptions(v, names=(k == "properties" and not names))
            for k, v in schema.items()
            if names or k != "description"
        }
    if isinstance(schema, list):
        return [without_descriptions(v) for v in schema]
    return schema


def surface(read: Read) -> dict[str, dict]:
    """What clients and the owner's phone are promised, where a file states it
    exactly. Raises an error when a file has moved or changed shape."""
    tools = {t["name"]: without_descriptions(t["inputSchema"]) for t in json.loads(read(TOOLS))["result"]["tools"]}
    resources = {r["uri"]: True for r in json.loads(read(RESOURCES))["result"]["resources"]}
    capabilities = json.loads(read(INITIALIZE))["result"]["capabilities"]
    manifest = ET.fromstring(read(MANIFEST))
    permissions = {e.attrib[ANDROID + "name"]: True for e in manifest.iter("uses-permission")}
    sdk = dict(manifest.find("uses-sdk").attrib)
    if not tools or not resources or not capabilities or not permissions:
        raise ValueError("a recorded contract is empty")
    return {
        "tools": tools,
        "MCP resources": resources,
        "MCP capabilities": capabilities,
        "Android permissions": permissions,
        "Android SDK levels": {k.removeprefix(ANDROID): v for k, v in sdk.items()},
    }


def surface_changes(read_old: Read, read_new: Read) -> list[str]:
    """Reading a file that has moved as empty would end the comparison without
    anyone noticing. So the new side must be readable, which fails the pull
    request that moves a file until this script follows it, and an old side that
    is not readable counts as a change."""
    unreadable = (OSError, ValueError, KeyError, TypeError, AttributeError, ET.ParseError)
    try:
        new = surface(read_new)
    except unreadable as e:
        raise SystemExit(f"Cannot read what DroidPod promises its clients ({e!r}). "
                         "If a file moved or changed shape, update scripts/release-bump.py.") from e
    try:
        old = surface(read_old)
    except unreadable:
        return ["the recorded contract cannot be compared with the one before"]
    changes = []
    for part in new:
        names = sorted(n for n in old[part].keys() | new[part].keys() if old[part].get(n) != new[part].get(n))
        if names:
            more = f" and {len(names) - 5} more" if len(names) > 5 else ""
            changes.append(f"{part} changed: {', '.join(names[:5])}{more}")
    return changes


def check(body: Optional[str], changed: list[str], changes: list[str]) -> Optional[str]:
    """What is wrong with a pull request's choice, or None."""
    if not shipped(changed):
        return None
    chosen = choice(body)
    if chosen is None:
        return "This pull request changes the app, and does not say whether it is a patch or a minor change."
    if chosen == "patch" and changes:
        return "This is marked as a patch, but it is a minor change: " + "; ".join(changes) + "."
    return None


def decide(commits: list[tuple[str, Optional[str]]], changes: list[str]) -> tuple[str, list[str]]:
    """The bump for commits that change the app, each with its choice. One that
    never made a choice counts as minor: too high a number misleads nobody."""
    if not commits:
        return "none", ["nothing that ships has changed"]
    reasons = [f"{chosen or 'minor (no choice was made)'}: {subject}" for subject, chosen in commits]
    if changes:
        return "minor", reasons + changes
    return ("patch" if all(chosen == "patch" for _, chosen in commits) else "minor"), reasons


def next_version(last: str, bump: str, current: str) -> str:
    """The version to release. `current`, the one in the files, is ahead of
    `last` when an earlier run set it and then failed; it is kept if it is
    enough for what has changed by now."""
    major, minor, patch = (int(n) for n in last.split("."))
    wanted = {"none": (major, minor, patch), "patch": (major, minor, patch + 1), "minor": (major, minor + 1, 0)}[bump]
    return ".".join(str(n) for n in max(wanted, tuple(int(n) for n in current.split("."))))


def run(*args: str) -> str:
    done = subprocess.run(args, capture_output=True, text=True)
    if done.returncode != 0:
        raise SystemExit(f"{' '.join(args[:3])} failed: {done.stderr.strip()}")
    return done.stdout


def reader(ref: str) -> Read:
    def read(path: str) -> str:
        done = subprocess.run(["git", "show", f"{ref}:{path}"], capture_output=True, text=True)
        if done.returncode != 0:
            raise FileNotFoundError(f"{path} at {ref}")
        return done.stdout

    return read


def changes_between(base: str, head: str) -> list[str]:
    return surface_changes(reader(base), reader(head))


def changed_files(base: str, head: str) -> list[str]:
    return run("git", "diff", "--name-only", "--no-renames", base, head).splitlines()


def merged_choice(repo: str, sha: str) -> Optional[str]:
    """The choice of the pull request that brought a commit to main."""
    pulls = json.loads(run("gh", "api", f"repos/{repo}/commits/{sha}/pulls"))
    merged = [p for p in pulls if p["merged_at"] and p["base"]["ref"] == "main"]
    return choice(merged[0]["body"]) if merged else None


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    for_check = commands.add_parser("check", help="Check a pull request's choice")
    for_check.add_argument("--event", required=True, help="GitHub's pull_request event file")
    for_check.add_argument("--base", default="HEAD^1", help="What it merges into (default: HEAD^1)")
    for_next = commands.add_parser("next", help="Decide the next release")
    for_next.add_argument("--repo", default="HyunSeob/droidpod")
    for_next.add_argument("--base", help="Last release tag (default: the newest v* tag before --head)")
    for_next.add_argument("--json", action="store_true", help="Emit JSON output")
    for command in (for_check, for_next):
        command.add_argument("--head", default="HEAD", help="(default: HEAD)")
    args = parser.parse_args()

    if args.command == "check":
        with open(args.event, encoding="utf-8") as event:
            body = json.load(event)["pull_request"]["body"]
        files = changed_files(args.base, args.head)
        problem = check(body, files, changes_between(args.base, args.head))
        if problem:
            print(f"::error title=Patch or minor?::{problem}")
            sys.exit(f"\n{problem}\n\n{HOW_TO_CHOOSE}")
        print(f"Release choice: {choice(body)}" if shipped(files) else "Nothing that ships has changed; no choice needed.")
        return

    base = args.base or run("git", "describe", "--tags", "--abbrev=0", "--match", "v[0-9]*", args.head).strip()
    commits = []
    for line in run("git", "log", "--first-parent", "--reverse", "--format=%H %s", f"{base}..{args.head}").splitlines():
        sha, subject = line.split(" ", 1)
        if not VERSION_COMMIT_RE.match(subject) and shipped(changed_files(f"{sha}^1", sha)):
            commits.append((subject, merged_choice(args.repo, sha)))
    bump, reasons = decide(commits, changes_between(base, args.head))
    current = ET.fromstring(reader(args.head)(MANIFEST)).attrib[ANDROID + "versionName"]
    version = next_version(base.removeprefix("v"), bump, current)

    if args.json:
        print(json.dumps({"base": base, "bump": bump, "version": version, "reasons": reasons}))
    else:
        print(f"{base} -> {bump}" + (f" (v{version})" if bump != "none" else ""))
        for reason in reasons:
            print(f"- {reason}")


if __name__ == "__main__":
    main()
