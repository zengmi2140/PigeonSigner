#!/usr/bin/env python3
"""Collect pinned dependency notices offline; never embed machine paths or dates."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import zipfile

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "app-android/build/generated/license-assets/licenses"
UPSTREAM = ROOT / "app-android/src/main/assets/licenses/upstream"


def notice(name):
    name = name.lower()
    return name.startswith(("license", "licence", "copying", "copyright", "notice"))


def store(data):
    digest = hashlib.sha256(data).hexdigest()
    path = OUT / "texts" / (digest + ".txt")
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)
    return "texts/" + path.name


def parse_args():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--maven-artifacts",
        type=Path,
        help="Optional tab-separated coordinate and archive path list resolved from releaseRuntimeClasspath",
    )
    return parser.parse_args()


def load_resolved_archives(manifest):
    resolved = {}
    for line in manifest.read_text(encoding="utf-8").splitlines():
        if not line.strip():
            continue
        coordinate, raw_path = line.split("\t", 1)
        resolved.setdefault(coordinate, []).append(Path(raw_path))
    return resolved


def main():
    args = parse_args()
    if OUT.exists():
        shutil.rmtree(OUT)
    OUT.mkdir(parents=True)
    packages = {}
    reached = set()
    for target in ("aarch64-linux-android", "x86_64-linux-android"):
        metadata = json.loads(subprocess.check_output([
            "cargo", "metadata", "--locked", "--offline", "--format-version", "1", "--filter-platform", target,
        ], cwd=ROOT))
        packages.update({p["id"]: p for p in metadata["packages"]})
        nodes = {n["id"]: n for n in metadata["resolve"]["nodes"]}
        pending = [p["id"] for p in metadata["packages"] if p["name"] == "oms-ffi"]
        seen = set()
        while pending:
            item = pending.pop()
            if item in seen:
                continue
            seen.add(item)
            pending.extend(d["pkg"] for d in nodes[item]["deps"]
                           if any(k["kind"] is None for k in d["dep_kinds"]))
        reached.update(seen)
    rust = []
    for item in sorted(reached, key=lambda i: (packages[i]["name"], packages[i]["version"])):
        package = packages[item]
        if "testing" in package["name"]:
            raise SystemExit("Forbidden testing backend in release dependency graph")
        folder = Path(package["manifest_path"]).parent
        files = sorted(p for p in folder.iterdir() if p.is_file() and notice(p.name))
        if package["source"] is None:
            files = [ROOT / "LICENSE-MIT", ROOT / "LICENSE-APACHE"]
        if not files:
            fallback = {"CC0-1.0": "CC0-1.0.txt", "MPL-2.0": "MPL-2.0.txt", "MITNFA": "MITNFA.txt"}
            license_name = package["license"]
            if license_name not in fallback:
                raise SystemExit("Missing upstream license: " + package["name"])
            files = [UPSTREAM / fallback[license_name]]
        rust.append({"crate": package["name"], "version": package["version"],
                     "license": package["license"] or "MIT OR Apache-2.0",
                     "source": package["repository"],
                     "notices": sorted({store(p.read_bytes()) for p in files})})
    maven = json.loads((ROOT / "ci/data/licenses/runtime-licenses.json").read_text())
    resolved_archives = load_resolved_archives(args.maven_artifacts) if args.maven_artifacts else None
    gradle_user_home = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")).expanduser()
    cache = gradle_user_home / "caches/modules-2/files-2.1"
    for artifact in maven:
        if not any("apache" in license_name.lower() for license_name in artifact["licenses"]):
            raise SystemExit("Unapproved Maven license: " + artifact["artifact"])
        group, name, version = artifact["artifact"].split(":")
        notices = set()
        if resolved_archives is not None:
            archives = sorted(resolved_archives.get(artifact["artifact"], ()))
        else:
            archives = sorted((cache / group / name / version).glob("*/*"))
        for archive in archives:
            if archive.suffix not in (".jar", ".aar"):
                continue
            with zipfile.ZipFile(archive) as bundle:
                for entry in sorted(bundle.namelist()):
                    if not entry.endswith("/") and notice(Path(entry).name):
                        notices.add(store(bundle.read(entry)))
        artifact["selected_license"] = "Apache-2.0"
        artifact["notices"] = sorted(notices)
    index = {"rust": rust, "maven": maven,
             "additional_notices": ["upstream/JNA.txt", "upstream/libffi.txt", "bip39-wordlist.txt"],
             "apache_license": "upstream/Apache-2.0.txt",
             "mpl_source": "https://github.com/mozilla/uniffi-rs/tree/v0.31.2"}
    (OUT / "index.json").write_text(json.dumps(index, ensure_ascii=True, indent=2) + "\n")
    print("License inventory: %d Rust crates, %d Maven coordinates" % (len(rust), len(maven)))


if __name__ == "__main__":
    main()
