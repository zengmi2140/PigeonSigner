#!/usr/bin/env python3
"""Fail on drift from the locally approved Android build tools."""
import json
import os
from pathlib import Path
import re
import subprocess

ROOT = Path(__file__).resolve().parent.parent


def output(*command):
    return subprocess.check_output(command, stderr=subprocess.STDOUT, text=True)


def main():
    pinned = json.loads((ROOT / "ci/toolchain.json").read_text())
    gradle = os.environ.get("OMS_GRADLE", str(Path.home() / ".local/share/oms-dev/gradle-8.13/bin/gradle"))
    bindgen = os.environ.get("OMS_BINDGEN", str(Path.home() / ".local/share/oms-dev/uniffi-0.31.2/bin/uniffi-bindgen"))
    for name, path, env in (("Gradle", gradle, "OMS_GRADLE"), ("uniffi-bindgen", bindgen, "OMS_BINDGEN")):
        assert os.access(path, os.X_OK), "%s not found at %s; set %s (see docs/development/快速开始.md)" % (name, path, env)
    actual = {"rust": output("rustc", "--version").split()[1],
              "java": re.search(r'version "([^"]+)"', output("java", "-version")).group(1),
              "gradle": re.search(r"^Gradle ([^\s]+)", output(gradle, "--version"), re.M).group(1),
              "uniffi_bindgen": output(bindgen, "--version").strip().split()[-1]}
    sdk = Path(os.environ["ANDROID_HOME"])
    actual["ndk"] = re.search(r"Pkg.Revision\s*=\s*(\S+)", (Path(os.environ["ANDROID_NDK_HOME"]) / "source.properties").read_text()).group(1)
    for key, value in actual.items():
        assert value == pinned[key], "Toolchain drift: %s expected %s, actual %s" % (key, pinned[key], value)
    catalog = (ROOT / "app-android/gradle/libs.versions.toml").read_text()
    for key in ("agp", "kotlin"):
        assert re.search(r'^' + key + r' = "' + re.escape(pinned[key]) + r'"$', catalog, re.M), "Pinned plugin drift: " + key
    assert (sdk / ("build-tools/" + pinned["build_tools"]) / "aapt").is_file()
    assert (sdk / ("platforms/android-" + pinned["compile_sdk"]) / "android.jar").is_file()
    config = (ROOT / "app-android/build.gradle.kts").read_text()
    assert 'buildToolsVersion = "' + pinned["build_tools"] + '"' in config
    assert 'ndkVersion = "' + pinned["ndk"] + '"' in config
    report = ROOT / "build/reports/android-toolchain.json"
    report.parent.mkdir(parents=True, exist_ok=True)
    report.write_text(json.dumps(pinned, indent=2) + "\n")
    print("Pinned Android toolchain passed: " + json.dumps(pinned, sort_keys=True))


if __name__ == "__main__":
    main()
