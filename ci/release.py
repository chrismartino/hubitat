#!/usr/bin/env python3
"""Creates a GitHub release for each package version that has none yet. Needs gh and GH_TOKEN."""
import json, os, re, subprocess, sys

RAW = "https://raw.githubusercontent.com/chrismartino/hubitat/main/"


def notes(folder, version):
    with open(os.path.join(folder, "CHANGELOG.md")) as f:
        found = re.search(rf"^## {re.escape(version)}\b[^\n]*\n(.*?)(?=^## |\Z)", f.read(), re.M | re.S)
    if not found or not found.group(1).strip():
        sys.exit(f"{folder}/CHANGELOG.md: no notes for {version}")
    return found.group(1).strip()


with open("repository.json") as f:
    packages = json.load(f)["packages"]
for pkg in packages:
    path = pkg["location"].removeprefix(RAW)
    folder = os.path.dirname(path)
    with open(path) as f:
        version = json.load(f)["version"]
    tag = f"{folder}-v{version}"
    if subprocess.run(["gh", "release", "view", tag], capture_output=True).returncode == 0:
        print(f"{tag}: already released")
        continue
    subprocess.run(["gh", "release", "create", tag, "--target", os.environ["GITHUB_SHA"],
                    "--title", f"{pkg['name']} {version}", "--notes", notes(folder, version)], check=True)
    print(f"{tag}: released")
