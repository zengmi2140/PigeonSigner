"""Shared Android package identity for build and connected-device checks."""
import os
from pathlib import Path
import re
import subprocess

ROOT = Path(__file__).resolve().parent.parent
LEGACY_APPLICATION_ID = "org.oms.signer"
LEGACY_TEST_APPLICATION_ID = LEGACY_APPLICATION_ID + ".test"
INSTRUMENTATION_RUNNER = "org.oms.signer.BindingInstrumentation"


def application_ids():
    application_id = (ROOT / "ci/android-package-id.txt").read_text().strip()
    if not re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+", application_id):
        raise ValueError("Invalid Android application ID: " + repr(application_id))
    if application_id == LEGACY_APPLICATION_ID:
        raise ValueError("The side-by-side application ID must differ from the legacy application ID")
    return application_id, application_id + ".test"


def instrumentation_component():
    _, test_application_id = application_ids()
    return test_application_id + "/" + INSTRUMENTATION_RUNNER


def package_id_from_apk(apk):
    sdk = Path(os.environ["ANDROID_HOME"])
    aapt = sdk / "build-tools/35.0.0/aapt"
    badging = subprocess.check_output([str(aapt), "dump", "badging", str(apk)], text=True)
    match = re.search(r"(?m)^package: name='([^']+)'", badging)
    if not match:
        raise ValueError("APK has no package identity: " + str(apk))
    return match.group(1)


def instrumentation_info(apk):
    sdk = Path(os.environ["ANDROID_HOME"])
    aapt = sdk / "build-tools/35.0.0/aapt"
    manifest = subprocess.check_output([str(aapt), "dump", "xmltree", str(apk), "AndroidManifest.xml"], text=True)
    blocks = re.findall(r"(?ms)^\s+E: instrumentation\b[^\n]*\n((?:^\s+A: [^\n]*\n)+)", manifest)
    if len(blocks) != 1:
        raise ValueError("Expected one instrumentation declaration in " + str(apk))
    name = re.search(r'android:name\([^)]*\)="([^"]+)"', blocks[0])
    target = re.search(r'android:targetPackage\([^)]*\)="([^"]+)"', blocks[0])
    if not name or not target:
        raise ValueError("Incomplete instrumentation declaration in " + str(apk))
    return name.group(1), target.group(1)
