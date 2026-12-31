#!/usr/bin/env python3
"""Checks what a merge of an upstream release can break in this fork.

* every hook into upstream's files is still there (docs/cloudflare.md)
* the texts are complete in every language and still fits upstream
* lists upstream texts that still name Tailscale, to look over after a merge
"""
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
APP = ROOT / "android-app"
SRC = "android-app/src/me/hyunseob/droidpod/"
HOOKS = [
    ("tsfunnel/main.go", "if cloudflareOnly {\n\t\tapp.serveCloudflare()"),
    ("tsfunnel/funnel_check.go", "publicHostname("),
    ("contract/events.txt", "TUNNEL_ERROR= |"),
    (SRC + "TsSupervisor.java", "CloudflareTunnel.putEnv(svc, env);"),
    (SRC + "BridgeService.java", "if (CloudflareTunnel.handleEvent(this, event)) return;"),
    (SRC + "BridgeService.java", "PACKAGE = CloudflareTunnel.appId();"),
    ("android-app/build.gradle", "apply from: 'cloudflare/cloudflare.gradle'"),
    (SRC + "MainActivity.java", "CloudflareUi.install(this, netCard);"),
    (SRC + "MainActivity.java", "CloudflareUi.adjust(this, "),
]
PLACEHOLDER = re.compile(r"%\d+\$[sd]")


def strings(path):
    return {e.get("name"): "".join(e.itertext()) for e in ET.parse(path).getroot() if e.tag == "string"}


errors = []
# CloudflareTunnel.appId() takes the process name up to a colon for the package name.
for name in ("AndroidManifest.xml", "engine-manifest.xml"):
    if re.search(r'android:process="[^:]', (APP / name).read_text(encoding="utf-8")):
        errors.append(f"{name}: a component's process has a name of its own, so CloudflareTunnel.appId() is wrong in it")
for name, text in HOOKS:
    if (ROOT / name).read_text(encoding="utf-8").count(text) != 1:
        errors.append(f"{name}: the hook `{text.split(chr(10))[0]}` is missing or doubled")
if subprocess.run(["git", "ls-files", ".github/workflows"], cwd=ROOT, capture_output=True, text=True).stdout:
    errors.append(".github/workflows is tracked: this fork runs no GitHub Actions")

upstream = strings(APP / "res/values/strings.xml")
replaced = strings(APP / "cloudflare/overrides/values/strings.xml")
folders = sorted(p.name for p in (APP / "res").glob("values*") if (p / "strings.xml").exists())
for part in ("res", "overrides"):
    source = APP / "cloudflare" / part / "values/strings.xml"
    base = strings(source)
    untranslated = {e.get("name") for e in ET.parse(source).getroot() if e.get("translatable") == "false"}
    for folder in folders:
        path = APP / "cloudflare" / part / folder / "strings.xml"
        if not path.exists():
            errors.append(f"{path.relative_to(ROOT)} is missing: upstream has a new language")
            continue
        got = strings(path)
        want = set(base) - (set() if folder == "values" else untranslated)
        for name in sorted(want ^ set(got)):
            errors.append(f"{part}/{folder}: {name} is {'missing' if name in want else 'not in values'}")
        for name, text in got.items():
            extra = set(PLACEHOLDER.findall(text)) - set(PLACEHOLDER.findall(upstream.get(name, "")))
            if extra:
                errors.append(f"{part}/{folder}: {name} uses {sorted(extra)}, which the app does not pass")
for name in replaced:
    if name not in upstream:
        errors.append(f"{name} replaces nothing: upstream removed or renamed it")

if "-v" in sys.argv:
    print("Upstream texts that name Tailscale and are not replaced (most are never shown here):")
    for name, text in upstream.items():
        if name not in replaced and re.search(r"tailscale|tailnet|funnel|tsnet", text, re.I):
            print(f"  {name}: {text[:90]}")
for e in errors:
    print("ERROR:", e)
print("Cloudflare hooks and texts:", "FAILED" if errors else "ok")
sys.exit(1 if errors else 0)
