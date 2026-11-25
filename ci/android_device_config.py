"""Shared Android package identity for build and connected-device checks."""
import json
import os
from pathlib import Path
import re
import subprocess

ROOT = Path(__file__).resolve().parent.parent
INSTRUMENTATION_RUNNER = "org.oms.signer.BindingInstrumentation"
RELEASE_TEST_VERSION_SUFFIX = "-release-test"


def android_sdk_paths():
    toolchain = json.loads((ROOT / "ci/toolchain.json").read_text())
    sdk = Path(os.environ["ANDROID_HOME"])
    build_tools = sdk / "build-tools" / toolchain["build_tools"]
    platform = sdk / "platforms" / ("android-" + toolchain["compile_sdk"])
    return {"aapt": build_tools / "aapt", "aapt2": build_tools / "aapt2", "apksigner": build_tools / "apksigner",
            "zipalign": build_tools / "zipalign", "android_jar": platform / "android.jar"}


def application_ids():
    application_id = (ROOT / "ci/android-package-id.txt").read_text().strip()
    if not re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+", application_id):
        raise ValueError("Invalid Android application ID: " + repr(application_id))
    return application_id, application_id + ".test"


def instrumentation_component():
    _, test_application_id = application_ids()
    return test_application_id + "/" + INSTRUMENTATION_RUNNER


def package_id_from_apk(apk):
    aapt = android_sdk_paths()["aapt"]
    badging = subprocess.check_output([str(aapt), "dump", "badging", str(apk)], text=True)
    match = re.search(r"(?m)^package: name='([^']+)'", badging)
    if not match:
        raise ValueError("APK has no package identity: " + str(apk))
    return match.group(1)


def instrumentation_info(apk):
    aapt = android_sdk_paths()["aapt"]
    manifest = subprocess.check_output([str(aapt), "dump", "xmltree", str(apk), "AndroidManifest.xml"], text=True)
    blocks = re.findall(r"(?ms)^\s+E: instrumentation\b[^\n]*\n((?:^\s+A: [^\n]*\n)+)", manifest)
    if len(blocks) != 1:
        raise ValueError("Expected one instrumentation declaration in " + str(apk))
    name = re.search(r'android:name\([^)]*\)="([^"]+)"', blocks[0])
    target = re.search(r'android:targetPackage\([^)]*\)="([^"]+)"', blocks[0])
    if not name or not target:
        raise ValueError("Incomplete instrumentation declaration in " + str(apk))
    return name.group(1), target.group(1)
