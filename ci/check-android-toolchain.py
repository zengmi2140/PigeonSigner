#!/usr/bin/env python3
"""Fail on drift from the locally approved Android build tools."""
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parent.parent
import sys

sys.path.insert(0, str(ROOT / "ci"))
from android_device_config import android_sdk_paths


def output(*command):
    return subprocess.check_output(command, stderr=subprocess.STDOUT, text=True)


def version_from_output(name, text):
    match = re.search(r"(?<![0-9A-Za-z.+-])([0-9]+\.[0-9]+\.[0-9]+)(?![0-9A-Za-z.+-])", text)
    assert match, "Could not parse %s version from: %s" % (name, text.strip())
    return match.group(1)


def configured_tool(env_name, command_name, fallback):
    return os.environ.get(env_name) or shutil.which(command_name) or fallback


def main():
    pinned = json.loads((ROOT / "ci/toolchain.json").read_text())
    args = dict(re.findall(r"^ARG (\w+)=(\S+)$", (ROOT / "Dockerfile.android").read_text(), re.M))
    for key in ("rust", "ndk", "build_tools", "compile_sdk", "gradle", "java", "cargo_ndk",
                "cargo_deny", "uniffi_bindgen", "container_rustup"):
        name = {"uniffi_bindgen": "UNIFFI", "container_rustup": "RUSTUP"}.get(key, key.upper()) + "_VERSION"
        if args.get(name) != pinned[key]:
            sys.exit(f"Dockerfile drift: {name} expected {pinned[key]}, actual {args.get(name)}")
    rust_toolchain = (ROOT / "rust-toolchain.toml").read_text()
    channel = re.search(r'(?m)^channel\s*=\s*"([^"]+)"', rust_toolchain)
    assert channel and channel.group(1) == pinned["rust"], \
        "Rust toolchain channel drift: expected %s" % pinned["rust"]
    catalog = (ROOT / "app-android/gradle/libs.versions.toml").read_text()
    for key in ("agp", "kotlin"):
        assert re.search(r'^' + key + r' = "' + re.escape(pinned[key]) + r'"$', catalog, re.M), "Pinned plugin drift: " + key
    config = (ROOT / "app-android/build.gradle.kts").read_text()
    assert 'buildToolsVersion = "' + pinned["build_tools"] + '"' in config
    assert 'ndkVersion = "' + pinned["ndk"] + '"' in config
    compile_sdk = re.search(r"(?m)^\s*compileSdk\s*=\s*([0-9]+)\s*$", config)
    assert compile_sdk and compile_sdk.group(1) == pinned["compile_sdk"], \
        "Android compileSdk drift: expected %s" % pinned["compile_sdk"]
    verification = ET.parse(ROOT / "app-android/gradle/verification-metadata.xml").getroot()
    if verification.findtext("{*}configuration/{*}verify-metadata") != "true":
        sys.exit("Gradle metadata verification must be enabled")
    if verification.findall(".//{*}trust") or verification.findall(".//{*}also-trust"):
        sys.exit("Gradle verification exceptions require separate review")
    artifacts = verification.findall(".//{*}artifact")
    if not artifacts:
        sys.exit("Empty Gradle verification metadata")
    for artifact in artifacts:
        hashes = artifact.findall("{*}sha256")
        if len(hashes) != 1 or not re.fullmatch("[0-9a-f]{64}", hashes[0].get("value", "")):
            sys.exit(f"Expected one SHA-256 for {artifact.get('name')}")
    if sys.argv[1:] == ["--config-only"]:
        print("Android toolchain declarations match")
        return
    if sys.argv[1:] == ["--container"]:
        assert output("rustup", "--version").split()[1] == pinned["container_rustup"], "rustup drift"
    gradle = configured_tool(
        "OMS_GRADLE", "gradle",
        str(Path.home() / ".local/share/oms-dev" / ("gradle-" + pinned["gradle"] + "/bin/gradle")),
    )
    bindgen = configured_tool(
        "OMS_BINDGEN", "uniffi-bindgen",
        str(Path.home() / ".local/share/oms-dev" /
            ("uniffi-" + pinned["uniffi_bindgen"] + "/bin/uniffi-bindgen")),
    )
    for name, path, env in (("Gradle", gradle, "OMS_GRADLE"), ("uniffi-bindgen", bindgen, "OMS_BINDGEN")):
        assert os.access(path, os.X_OK), "%s not found at %s; set %s (see docs/en/development/quick-start.md)" % (name, path, env)
    actual = {"rust": output("rustc", "--version").split()[1],
              "java": re.search(r'version "([^"]+)"', output("java", "-version")).group(1),
              "gradle": re.search(r"^Gradle ([^\s]+)", output(gradle, "--version"), re.M).group(1),
              "uniffi_bindgen": output(bindgen, "--version").strip().split()[-1],
              "cargo_ndk": version_from_output("cargo-ndk", output("cargo", "ndk", "--version")),
              "cargo_deny": version_from_output("cargo-deny", output("cargo", "deny", "--version"))}
    actual["ndk"] = re.search(r"Pkg.Revision\s*=\s*(\S+)", (Path(os.environ["ANDROID_NDK_HOME"]) / "source.properties").read_text()).group(1)
    for key, value in actual.items():
        assert value == pinned[key], "Toolchain drift: %s expected %s, actual %s" % (key, pinned[key], value)
    sdk_paths = android_sdk_paths()
    assert sdk_paths["aapt"].is_file()
    assert sdk_paths["android_jar"].is_file()
    report = ROOT / "build/reports/android-toolchain.json"
    report.parent.mkdir(parents=True, exist_ok=True)
    report.write_text(json.dumps(pinned, indent=2) + "\n")
    print("Pinned Android toolchain passed: " + json.dumps(pinned, sort_keys=True))


if __name__ == "__main__":
    main()
