#!/usr/bin/env python3
"""Checks what an APK holds besides the app's own code; CI and releases run it.

Usage: check-apk.py <apk> <abi>

- The native libraries, and no others: libtsfunnel.so stored, because it is run
  as a program from where Android extracts it (AGENTS.md), and libcef.so, the
  managed browser's engine, compressed, because it takes 215 MB otherwise.
- The licenses and notices for the browser engine and libtsgo.
"""

import sys
import zipfile

NOTICES = [
    "THIRD_PARTY_NOTICES.md", "CEFRIUM_NOTICE.txt", "LGPL-3.0.txt", "GPL-3.0.txt",
    "LIBTSGO_LICENSE.txt", "LIBTSGO_NOTICE.txt",
]


def problems(path, abi):
    found = []
    methods = {zipfile.ZIP_STORED: "stored", zipfile.ZIP_DEFLATED: "compressed"}
    wanted = {
        f"lib/{abi}/libtsfunnel.so": zipfile.ZIP_STORED,
        f"lib/{abi}/libcef.so": zipfile.ZIP_DEFLATED,
        **{f"assets/{name}": zipfile.ZIP_DEFLATED for name in NOTICES},
    }
    with zipfile.ZipFile(path) as apk:
        names = apk.namelist()
        libraries = sorted(n for n in names if n.startswith("lib/") and not n.endswith("/"))
        expected = sorted(n for n in wanted if n.startswith("lib/"))
        if libraries != expected:
            found.append(f"native libraries are {libraries}, expected {expected}")
        for name, method in wanted.items():
            if names.count(name) != 1:
                found.append(f"{name} is there {names.count(name)} times, expected once")
                continue
            info = apk.getinfo(name)
            if info.compress_type != method:
                is_now = methods.get(info.compress_type, info.compress_type)
                found.append(f"{name} is {is_now}, expected {methods[method]}")
            if info.file_size == 0:
                found.append(f"{name} is empty")
    return found


def main():
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    found = problems(sys.argv[1], sys.argv[2])
    for each in found:
        print(f"ERROR: {each}", file=sys.stderr)
    if found:
        sys.exit(1)
    print(f"{sys.argv[1]}: libraries and notices are as they should be ({sys.argv[2]})")


if __name__ == "__main__":
    main()
