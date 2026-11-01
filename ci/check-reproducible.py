#!/usr/bin/env python3
"""Build two distinct clean directories without project/native caches; compare unsigned APKs."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parent.parent
REPRODUCIBILITY_EVIDENCE_DIR = ROOT / "docs/reports/evidence/factory-reset"
ARCHIVED_RESULT_JSON_FILENAMES = {
    "release-reproducible-first.json",
    "release-reproducible-second.json",
    "release-reproducible-comparison.json",
    "release-reproducible-source-files.json",
}
SNAPSHOT_IGNORES = (
    ".git", "target", "build", ".gradle", ".kotlin", "jniLibs", "local.properties", ".DS_Store", "__pycache__")


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def ignore_snapshot(directory, names):
    ignored = set(shutil.ignore_patterns(*SNAPSHOT_IGNORES)(directory, names))
    if Path(directory).resolve() == REPRODUCIBILITY_EVIDENCE_DIR:
        ignored.update(ARCHIVED_RESULT_JSON_FILENAMES)
    return ignored


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    output = args.out.resolve()
    output.mkdir(parents=True, exist_ok=True)
    subprocess.run(["python3", "ci/check-android-toolchain.py"], cwd=ROOT, check=True)
    candidate = ROOT / "app-android/build/outputs/apk/release/PigeonSigner-release-unsigned.apk"
    assert candidate.is_file(), "Run check-android.sh first to produce the unsigned candidate"
    candidate_sha = digest(candidate)
    records = []
    with tempfile.TemporaryDirectory(prefix="oms-clean-release-") as temporary:
        snapshot = Path(temporary) / "source"
        # Exclude only the exact archived JSON results from their source snapshot.
        shutil.copytree(ROOT, snapshot, ignore=ignore_snapshot)
        sources = {str(path.relative_to(snapshot)): digest(path) for path in sorted(snapshot.rglob("*")) if path.is_file()}
        (output / "source-files.json").write_text(json.dumps(sources, indent=2) + "\n")
        for name in ("first", "second"):
            folder = Path(temporary) / name
            shutil.copytree(snapshot, folder)
            env = dict(os.environ)
            env.pop("CARGO_TARGET_DIR", None)
            with (output / (name + ".log")).open("w") as log:
                subprocess.run(["sh", "scripts/build-android.sh", "--native-only"], cwd=folder, env=env,
                               stdout=log, stderr=subprocess.STDOUT, check=True)
                gradle = env.get("OMS_GRADLE", str(Path.home() / ".local/share/oms-dev/gradle-8.13/bin/gradle"))
                subprocess.run([gradle, "-p", "app-android", "--offline", "--no-build-cache", "--console=plain",
                                "assembleRelease", "runtimeInventory"], cwd=folder, env=env,
                               stdout=log, stderr=subprocess.STDOUT, check=True)
                apk = folder / "app-android/build/outputs/apk/release/PigeonSigner-release-unsigned.apk"
                subprocess.run(["python3", "ci/check-package.py", str(apk)], cwd=folder, env=env,
                               stdout=log, stderr=subprocess.STDOUT, check=True)
            with zipfile.ZipFile(apk) as bundle:
                entries = {entry: hashlib.sha256(bundle.read(entry)).hexdigest() for entry in sorted(bundle.namelist())}
            bindings = {str(path.relative_to(folder)): digest(path)
                        for path in sorted((folder / "app-android/src/main/generated").rglob("*.kt"))}
            record = {"apk_sha256": digest(apk), "entries": entries, "bindings": bindings}
            (output / (name + ".json")).write_text(json.dumps(record, indent=2) + "\n")
            shutil.copy2(apk, output / (name + "-unsigned.apk"))
            records.append(record)
            print("Clean build " + name + ": " + record["apk_sha256"], flush=True)
    differences = {key: [entry for entry in sorted(set(records[0][key]) | set(records[1][key]))
                         if records[0][key].get(entry) != records[1][key].get(entry)] for key in ("entries", "bindings")}
    result = {"equal": records[0] == records[1], "differences": differences,
              "apk_sha256": [record["apk_sha256"] for record in records]}
    result["candidate_sha256"] = candidate_sha
    result["equal"] = result["equal"] and candidate_sha == records[0]["apk_sha256"]
    (output / "comparison.json").write_text(json.dumps(result, indent=2) + "\n")
    assert result["equal"], "Clean unsigned builds differ; inspect comparison.json"
    print("PASS: clean unsigned APK bytes, ZIP entries, native libraries and bindings match")


if __name__ == "__main__":
    main()
