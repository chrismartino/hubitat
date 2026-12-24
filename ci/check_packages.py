#!/usr/bin/env python3
"""Checks that the HPM manifests match the files in this repository. Standard library only."""
import json, os, re, subprocess, sys, uuid

RAW = "https://raw.githubusercontent.com/chrismartino/hubitat/main/"
errors = []


def check(ok, msg):
    if not ok:
        errors.append(msg)


def load(path):
    try:
        with open(path) as f:
            return json.load(f)
    except (OSError, ValueError) as e:
        errors.append(f"{path}: {e}")
        return None


def local(url, where):
    if not url.startswith(RAW):
        errors.append(f"{where}: {url} is not under {RAW}")
        return None
    path = url[len(RAW):]
    check(os.path.isfile(path), f"{where}: {path} does not exist")
    return path if os.path.isfile(path) else None


def base_version(path):
    base = os.environ.get("BASE_REF")
    if not base:
        return None
    r = subprocess.run(["git", "show", f"origin/{base}:{path}"], capture_output=True, text=True)
    return json.loads(r.stdout).get("version") if r.returncode == 0 else None


def changed(folder):
    base = os.environ.get("BASE_REF")
    if not base:
        return []
    r = subprocess.run(["git", "diff", "--name-only", f"origin/{base}...HEAD", "--", folder],
                       capture_output=True, text=True, check=True)
    return [p for p in r.stdout.split() if p.endswith(".groovy")]


ids, listed = set(), set()
for pkg in (load("repository.json") or {}).get("packages", []):
    for key in ("name", "category", "location", "description"):
        check(pkg.get(key), f"repository.json: package is missing {key}")
    mpath = local(pkg.get("location", ""), "repository.json")
    if not mpath:
        continue
    listed.add(mpath)
    m = load(mpath)
    if m is None:
        continue
    folder, version = os.path.dirname(mpath), m.get("version", "")
    for key in ("packageName", "author", "version", "minimumHEVersion", "dateReleased", "licenseFile"):
        check(m.get(key), f"{mpath}: missing {key}")
    check(re.fullmatch(r"\d+\.\d+\.\d+", version), f"{mpath}: version must look like 1.2.3")
    check(re.fullmatch(r"\d{4}-\d{2}-\d{2}", m.get("dateReleased", "")), f"{mpath}: dateReleased must be YYYY-MM-DD")
    local(m.get("licenseFile", ""), mpath)
    with open(os.path.join(folder, "CHANGELOG.md")) as f:
        check(f"## {version}" in f.read(), f"{folder}/CHANGELOG.md: no entry for {version}")
    if changed(folder):
        old = base_version(mpath)
        parts = lambda v: [int(n) for n in re.findall(r"\d+", v)]
        check(not old or parts(version) > parts(old), f"{mpath}: code changed, so the version must be higher than {old}")
    for item in m.get("drivers", []) + m.get("apps", []):
        ident = item.get("id", "")
        try:
            check(uuid.UUID(ident).version == 4, f"{mpath}: id {ident} is not a version 4 UUID")
        except ValueError:
            errors.append(f"{mpath}: bad id {ident!r}")
        check(ident not in ids, f"{mpath}: duplicate id {ident}")
        ids.add(ident)
        path = local(item.get("location", ""), mpath)
        if not path:
            continue
        with open(path) as f:
            src = f.read()
        for key in ("name", "namespace"):
            found = re.search(r'definition\s*\(.*?\b' + key + r':\s*"([^"]*)"', src)
            check(found and found.group(1) == item.get(key), f"{path}: definition {key} differs from {mpath}")
        check(f'importUrl: "{item["location"]}"' in src, f"{path}: importUrl must equal the manifest location")
        check(f"Version {version}" in src, f"{path}: header must say Version {version}")

tracked = subprocess.run(["git", "ls-files", "-co", "--exclude-standard"], capture_output=True, text=True, check=True).stdout.split("\n")
for path in filter(None, tracked):
    if path.endswith("packageManifest.json"):
        check(path in listed, f"{path}: not listed in repository.json")
    if path == "LICENSE" or not os.path.isfile(path):
        continue
    check(os.path.basename(path) not in (".env", "devices.json", "tinytuya.json", "tuya-raw.json", "snapshot.json"), f"{path}: must never be committed")
    with open(path, errors="replace") as f:
        check(not re.search(r"\b(192\.168|10\.\d{1,3}|172\.(1[6-9]|2\d|3[01]))\.\d{1,3}\.\d{1,3}\b", f.read()),
              f"{path}: contains a private IP address")

for e in errors:
    print("FAIL", e)
print("package checks:", "failed" if errors else "ok")
sys.exit(1 if errors else 0)
