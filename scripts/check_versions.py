#!/usr/bin/env python3
"""Fail closed before publishing inconsistent Android/server release versions."""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[1]

def versions(root=ROOT):
    version = (root / "VERSION").read_text().strip()
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version):
        raise ValueError("VERSION must be a stable numeric X.Y.Z version")
    code = int((root / "VERSION_CODE").read_text().strip())
    if code <= 0 or code > 2100000000:
        raise ValueError("VERSION_CODE is outside Android's supported range")
    cargo = (root / "server/Cargo.toml").read_text()
    package = cargo.split("[package]", 1)[1].split("\n[", 1)[0]
    match = re.search(r'^version\s*=\s*"([^"]+)"', package, re.M)
    if not match or match.group(1) != version:
        raise ValueError("Cargo package version does not match VERSION")
    return version, code

if __name__ == "__main__":
    version, code = versions()
    if len(sys.argv) > 1 and sys.argv[1] != "v" + version:
        raise SystemExit("Release tag does not match VERSION")
    print("Validated release version %s / Android code %d" % (version, code))
