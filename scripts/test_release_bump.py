#!/usr/bin/env python3
"""Tests for release-bump.py: what a pull request has to say, and what follows."""

import importlib.util
import json
import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent
spec = importlib.util.spec_from_file_location("release_bump", ROOT / "scripts/release-bump.py")
rb = importlib.util.module_from_spec(spec)
spec.loader.exec_module(rb)

SRC = ["android-app/src/me/hyunseob/droidpod/ScreenTree.java"]


def repo(path):
    return (ROOT / path).read_text(encoding="utf-8")


def edited(path, edit):
    """The repository's files with one of them changed. edit returns None to
    take the file away."""
    def read(wanted):
        if wanted != path:
            return repo(wanted)
        text = edit(repo(path))
        if text is None:
            raise FileNotFoundError(path)
        return text
    return read


def edited_json(path, edit):
    def change(text):
        data = json.loads(text)
        edit(data["result"])
        return json.dumps(data)
    return edited(path, change)


class Choice(unittest.TestCase):
    def test_one_box(self):
        self.assertEqual(rb.choice("- [x] Patch: a fix\n- [ ] Minor: new"), "patch")
        self.assertEqual(rb.choice("- [ ] Patch\r\n- [X] Minor\r\n"), "minor")
        self.assertEqual(rb.choice("Adds a tool.\n\n- [x] **Minor**: a new tool"), "minor")

    def test_none_or_both(self):
        for body in (None, "", "Just text", "- [ ] Patch\n- [ ] Minor", "- [x] Patch\n- [x] Minor", "- [x] Patches"):
            self.assertIsNone(rb.choice(body), body)

    def test_the_template_itself_chooses_nothing(self):
        template = repo(".github/pull_request_template.md")
        self.assertIsNone(rb.choice(template))
        self.assertEqual(rb.choice(template.replace("[ ] Patch", "[x] Patch")), "patch")
        self.assertEqual(rb.choice(template.replace("[ ] Minor", "[x] Minor")), "minor")

    def test_a_comment_does_not_choose(self):
        self.assertIsNone(rb.choice("<!--\n- [x] Patch\n-->\n- [ ] Minor"))


class Shipped(unittest.TestCase):
    def test_what_does_not_ship(self):
        self.assertEqual(rb.shipped([
            "docs/tools.md", "README.md", "SKILL.md", ".github/workflows/ci.yml", ".gitignore", "contract/mcp-tools.json",
            "scripts/release-bump.py", "tsfunnel/mcp_test.go", "android-app/test.sh",
            "android-app/test-robolectric/golden/tree-rows.txt", "android-app/test/me/hyunseob/droidpod/GuardTextTest.java",
        ]), [])

    def test_only_embedded_skill_guides_ship(self):
        names = ["phone.md", "browser.md", "handoff-and-scripts.md", "ops.md"]
        docs = ["SKILL.md"] + ["references/" + name for name in names]
        embedded = ["tsfunnel/guides/" + name for name in ["guide.md", "migration.md", *names]]
        self.assertEqual(rb.shipped(docs + embedded), embedded)

    def test_browser_docs_and_bundled_notices(self):
        bundled = ["android-app/assets/THIRD_PARTY_NOTICES.md", "tsfunnel/guides/guide.md"]
        self.assertEqual(rb.shipped([
            "plans/droidpod-1.0.md", "plans/droidpod-browser.md", "android-app/BROWSER_RPC.md",
            *bundled,
        ]), bundled)

    def test_what_ships_and_anything_unknown(self):
        paths = SRC + ["android-app/res/values/strings.xml", "android-app/AndroidManifest.xml", "tsfunnel/mcp.go",
                       "tsfunnel/guides/guide.md", "server.json", "core/new.go", "android-app/kotlin/Main.kt"]
        self.assertEqual(rb.shipped(paths), paths)


class Check(unittest.TestCase):
    def test_a_choice_is_required_when_the_app_changes(self):
        self.assertIn("does not say", rb.check("Fixes it.", SRC, []))
        self.assertIsNone(rb.check("- [x] Patch", SRC, []))
        self.assertIsNone(rb.check("- [x] Minor", SRC, []))

    def test_no_choice_for_docs(self):
        self.assertIsNone(rb.check(None, ["docs/tools.md", "README.md"], []))

    def test_a_patch_may_not_change_the_contract(self):
        self.assertIn("tools changed", rb.check("- [x] Patch", SRC, ["tools changed: phone_new"]))
        self.assertIsNone(rb.check("- [x] Minor", SRC, ["tools changed: phone_new"]))


class Surface(unittest.TestCase):
    def changes(self, read):
        return rb.surface_changes(repo, read)

    def test_the_same(self):
        self.assertEqual(self.changes(repo), [])

    def test_tools(self):
        def new_tool(result):
            result["tools"].append({"name": "phone_new", "inputSchema": {"type": "object"}})
        def new_option(result):
            result["tools"][0]["inputSchema"]["properties"]["description"] = {"type": "string"}
        def reworded(result):
            for tool in result["tools"]:
                tool["description"] = "Better words."
                for argument in tool["inputSchema"].get("properties", {}).values():
                    argument["description"] = "Better words."
        self.assertEqual(self.changes(edited_json(rb.TOOLS, new_tool)), ["tools changed: phone_new"])
        self.assertEqual(len(self.changes(edited_json(rb.TOOLS, new_option))), 1)
        self.assertEqual(self.changes(edited_json(rb.TOOLS, reworded)), [])

    def test_version_in_initialize(self):
        self.assertEqual(self.changes(edited_json(rb.INITIALIZE, lambda r: r["serverInfo"].update(version="9.9.9"))), [])
        self.assertEqual(len(self.changes(edited_json(rb.INITIALIZE, lambda r: r["capabilities"].update(prompts={})))), 1)

    def test_manifest(self):
        add = lambda line: lambda text: text.replace("<application", line + "\n    <application", 1)
        self.assertEqual(
            self.changes(edited(rb.MANIFEST, add('<uses-permission android:name="android.permission.CAMERA" />'))),
            ["Android permissions changed: android.permission.CAMERA"])
        self.assertEqual(
            self.changes(edited(rb.MANIFEST, lambda t: t.replace('minSdkVersion="', 'minSdkVersion="1'))),
            ["Android SDK levels changed: minSdkVersion"])
        self.assertEqual(
            self.changes(edited(rb.MANIFEST, lambda t: t.replace('versionName="', 'versionName="9'))), [])

    def test_a_file_that_moves_is_noticed(self):
        for path in (rb.TOOLS, rb.RESOURCES, rb.INITIALIZE, rb.MANIFEST):
            for gone in (lambda text: None, lambda text: '{"result": {}}', lambda text: ""):
                with self.assertRaises(SystemExit, msg=path):
                    rb.surface_changes(repo, edited(path, gone))
                self.assertEqual(len(rb.surface_changes(edited(path, gone), repo)), 1, path)


class Next(unittest.TestCase):
    def test_patch_only_when_all_are(self):
        self.assertEqual(rb.decide([("a", "patch"), ("b", "patch")], [])[0], "patch")
        self.assertEqual(rb.decide([("a", "patch"), ("b", "minor")], [])[0], "minor")
        self.assertEqual(rb.decide([("a", "patch"), ("b", None)], [])[0], "minor")
        self.assertEqual(rb.decide([("a", "patch")], ["tools changed: x"])[0], "minor")
        self.assertEqual(rb.decide([], [])[0], "none")

    def test_versions(self):
        self.assertEqual(rb.next_version("0.7.19", "patch", "0.7.19"), "0.7.20")
        self.assertEqual(rb.next_version("0.7.19", "minor", "0.7.19"), "0.8.0")
        self.assertEqual(rb.next_version("0.7.19", "none", "0.7.19"), "0.7.19")

    def test_a_version_an_earlier_run_set_is_kept_when_it_is_enough(self):
        self.assertEqual(rb.next_version("0.8.0", "patch", "0.8.1"), "0.8.1")
        self.assertEqual(rb.next_version("0.8.0", "minor", "0.8.1"), "0.9.0")
        self.assertEqual(rb.next_version("0.8.0", "minor", "0.9.0"), "0.9.0")
        self.assertEqual(rb.next_version("0.8.0", "patch", "0.9.0"), "0.9.0")


if __name__ == "__main__":
    unittest.main()
