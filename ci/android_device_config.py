"""Shared Android package identity for build and connected-device checks."""
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import uuid
from contextlib import contextmanager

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


def restore_test_language(adb, component, checkpoint):
    """Run only after checking termination, since instrumentation starts the app process."""
    result = subprocess.run(adb + ["shell", "am", "instrument", "-w", "-e", "suite", "restorelanguage",
                                   "-e", "language_checkpoint", checkpoint, component],
                            capture_output=True, text=True, check=True, timeout=30)
    results = result.stdout.splitlines()
    if ("INSTRUMENTATION_CODE: -1" not in results or not any(
            "INSTRUMENTATION_RESULT: result=" + result in results for result in (
                "PASS: restored application language", "PASS: no application language checkpoint"))):
        raise RuntimeError("Failed to restore application language: " + result.stdout)


@contextmanager
def test_language_checkpoint(adb, application_id, component):
    """Restore only this run's checkpoint, including when instrumentation never starts."""
    checkpoint = uuid.uuid4().hex

    def cleanup():
        # A timed-out adb client may leave instrumentation alive and still writing the preference.
        subprocess.run(adb + ["shell", "am", "force-stop", application_id], check=True, timeout=30)
        restore_test_language(adb, component, checkpoint)

    try:
        yield checkpoint
    except BaseException:
        try:
            cleanup()
        except Exception as cleanup_error:
            print("FAIL: language restoration after test failure: " + repr(cleanup_error), file=sys.stderr, flush=True)
        raise
    else:
        cleanup()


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
