#!/usr/bin/env python3
"""Mandatory connected-device gate; absence/unauthorized devices are failures."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import zipfile

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "ci"))
from android_device_config import (LEGACY_APPLICATION_ID, LEGACY_TEST_APPLICATION_ID, application_ids, instrumentation_component,
                                  instrumentation_info, package_id_from_apk)


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def payload(path):
    with zipfile.ZipFile(path) as bundle:
        return {name: hashlib.sha256(bundle.read(name)).hexdigest() for name in bundle.namelist()
                if not (name == "META-INF/MANIFEST.MF" or (name.startswith("META-INF/") and name.endswith((".RSA", ".DSA", ".EC", ".SF"))))}


def git_evidence():
    commit = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    status = subprocess.check_output(["git", "status", "--porcelain=v1", "--untracked-files=all"], cwd=ROOT, text=True)
    paths = sorted(line[3:] for line in status.splitlines())
    diff = subprocess.check_output(["git", "diff", "--binary", "HEAD"], cwd=ROOT)
    digest = hashlib.sha256(b"tracked-diff\0" + diff)
    content_digests = {}
    for relative in paths:
        path = ROOT / relative
        content_digest = hashlib.sha256(path.read_bytes()).hexdigest() if path.is_file() else None
        content_digests[relative] = content_digest
        digest.update(relative.encode("utf-8") + b"\0" + (content_digest or "<deleted>").encode("ascii") + b"\0")
    return {"commit": commit, "working_tree_paths": paths, "working_tree_file_sha256": content_digests,
            "working_tree_diff_sha256": digest.hexdigest()}


def installed_package_snapshot(adb, application_id):
    paths = subprocess.check_output(adb + ["shell", "pm", "path", application_id], text=True).strip().splitlines()
    if not paths or any(not line.startswith("package:") for line in paths):
        return None
    details = subprocess.check_output(adb + ["shell", "dumpsys", "package", application_id], text=True)
    code_path = re.search(r"(?m)^\s+codePath=(\S+)", details)
    version_code = re.search(r"(?m)^\s+versionCode=(\d+)", details)
    version_name = re.search(r"(?m)^\s+versionName=(\S+)", details)
    first_install = re.search(r"(?m)^\s+firstInstallTime=(.+)", details)
    last_update = re.search(r"(?m)^\s+lastUpdateTime=(.+)", details)
    assert code_path and version_code and version_name and first_install and last_update, \
        "Could not record installed package identity"
    return {"application_id": application_id, "apk_paths": [line.removeprefix("package:") for line in paths],
            "code_path": code_path.group(1), "version_code": int(version_code.group(1)),
            "version_name": version_name.group(1),
            "first_install_time": first_install.group(1).strip(), "last_update_time": last_update.group(1).strip()}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--variant", choices=("both", "debug", "release"), default="both",
                        help="Run the complete gate for both variants (default) or one named variant")
    args = parser.parse_args()
    out = args.out.resolve()
    out.mkdir(parents=True, exist_ok=True)
    adb = ["adb", "-d"]
    assert subprocess.check_output(adb + ["get-state"], text=True).strip() == "device", "An authorized USB device is required"
    serial = subprocess.check_output(adb + ["get-serialno"], text=True).strip()
    gradle = os.environ.get("OMS_GRADLE", str(Path.home() / ".local/share/oms-dev/gradle-8.13/bin/gradle"))
    assert os.access(gradle, os.X_OK), "Gradle not found at %s; set OMS_GRADLE (see docs/development/快速开始.md)" % gradle
    report = {"device": serial, "model": subprocess.check_output(adb + ["shell", "getprop", "ro.product.model"], text=True).strip(),
              "android": subprocess.check_output(adb + ["shell", "getprop", "ro.build.version.release"], text=True).strip(),
              "git": git_evidence(), "variants": {}}
    application_id, test_application_id = application_ids()
    assert application_id != LEGACY_APPLICATION_ID and test_application_id != LEGACY_APPLICATION_ID + ".test"
    legacy_before = installed_package_snapshot(adb, LEGACY_APPLICATION_ID)
    assert legacy_before is not None, "The legacy app must remain installed for side-by-side acceptance"
    legacy_test_before = installed_package_snapshot(adb, LEGACY_TEST_APPLICATION_ID)
    report["application_id"] = application_id
    report["test_application_id"] = test_application_id
    report["instrumentation_runner"] = "org.oms.signer.BindingInstrumentation"
    report["legacy_application_before"] = legacy_before
    report["legacy_test_application_before"] = legacy_test_before
    unsigned = ROOT / "app-android/build/outputs/apk/release/PigeonSigner-release-unsigned.apk"
    assert unsigned.is_file(), "Run check-android.sh first to produce the unsigned candidate"
    candidate_payload = payload(unsigned)
    report["unsigned_apk_sha256"] = sha(unsigned)

    def run(command, name, timeout=600, env=None):
        log = out / (name + ".log")
        with log.open("w") as stream:
            subprocess.run(command, cwd=ROOT, env=env, stdout=stream, stderr=subprocess.STDOUT, check=True, timeout=timeout)
        return log

    try:
        for variant in (("debug", "release") if args.variant == "both" else (args.variant,)):
            title = variant.capitalize()
            command = [gradle, "-p", "app-android", "--offline", "--console=plain"]
            if variant == "release":
                command.append("-Poms.releaseTest=true")
                run(command + ["clean"], variant + "-clean")
            run(command + ["assemble" + title, "assemble" + title + "AndroidTest"], variant + "-build")
            apk = ROOT / ("app-android/build/outputs/apk/" + variant + "/PigeonSigner-" + variant + ".apk")
            test_apk = ROOT / ("app-android/build/outputs/apk/androidTest/" + variant + "/PigeonSigner-" + variant + "-androidTest.apk")
            assert package_id_from_apk(apk) == application_id, "Product APK does not use the configured independent application ID"
            assert package_id_from_apk(test_apk) == test_application_id, "Android test APK does not use the independent test application ID"
            assert instrumentation_info(test_apk) == ("org.oms.signer.BindingInstrumentation", application_id), \
                "Instrumentation runner must target only the independent product APK"
            if variant == "release":
                assert payload(apk) == candidate_payload, "Signed device release differs from unsigned candidate payload"
            run(adb + ["install", "-r", str(apk)], variant + "-install")
            run(adb + ["install", "-r", str(test_apk)], variant + "-install-test")
            run(adb + ["shell", "pm", "grant", application_id, "android.permission.CAMERA"],
                variant + "-prepare-camera-permission")
            component = instrumentation_component()
            device_env = dict(os.environ, OMS_ANDROID_APPLICATION_ID=application_id,
                              OMS_ANDROID_TEST_APPLICATION_ID=test_application_id,
                              OMS_ANDROID_INSTRUMENTATION_COMPONENT=component)
            binding = run(adb + ["shell", "am", "instrument", "-w", component], variant + "-binding", 180)
            content = binding.read_text()
            assert "INSTRUMENTATION_RESULT: result=PASS:" in content and "INSTRUMENTATION_CODE: -1" in content and "result=FAIL" not in content
            card = run(adb + ["shell", "am", "instrument", "-w", "-e", "suite", "card",
                              component], variant + "-card")
            card_content = card.read_text()
            assert "PASS: card FFI error mapping" in card_content and "INSTRUMENTATION_CODE: -1" in card_content and "result=FAIL" not in card_content
            logs = []
            for suite, case in (("camera", "0"), ("account", "0"), ("review", "0"), ("signing", "0"), ("signing", "1"), ("cardinit", "0"), ("cardinit", "1"), ("cardreset", "0"), ("cardreset", "1"), ("cardreset", "2")):
                logs.append(run(["python3", "ci/check-host-process.py", suite, case], variant + "-" + suite + "-" + case, 180, device_env))
            cases = [(phase, "retain") for phase in range(5)] + [(phase, event) for phase in (0, 1, 2, 4, 5, 6) for event in ("home", "shade", "recents", "screen-off", "recreate")]
            cases += [(phase, "kill") for phase in range(5)] + [(3, "sign-cancel"), (3, "sign-background")]
            cases += [(7, event) for event in ("home", "shade", "recents", "screen-off", "recreate", "kill")]
            cases += [(0, "card-pending"), (0, "entry"), (0, "permissions")] + [(phase, "quick-return") for phase in (0, 1, 2, 4, 5)]
            cases.sort(key=lambda case: case[1] == "screen-off")
            for phase, operation in cases:
                run(["python3", "ci/check-product-lifecycle.py", "--phase", str(phase), "--operation", operation],
                    variant + "-lifecycle-" + str(phase) + "-" + operation, 200, device_env)
            run(["python3", "ci/check-signing-exports.py", "--out", str(out / (variant + "-core.json"))]
                + [str(path) for path in logs if "-signing-" in path.name], variant + "-core", 180)
            report["variants"][variant] = {"apk_sha256": sha(apk), "test_apk_sha256": sha(test_apk),
                                            "lifecycle_cases": len(cases), "passed": True}
            print("PASS device: " + variant, flush=True)
        report["passed"] = True
    except Exception as error:
        report["failure"] = type(error).__name__ + ": " + str(error)
        raise
    finally:
        subprocess.run(adb + ["shell", "am", "force-stop", application_id], check=True)
        legacy_after = installed_package_snapshot(adb, LEGACY_APPLICATION_ID)
        legacy_test_after = installed_package_snapshot(adb, LEGACY_TEST_APPLICATION_ID)
        report["legacy_unchanged"] = legacy_after == legacy_before and legacy_test_after == legacy_test_before
        report["legacy_application_after"] = legacy_after
        report["legacy_test_application_after"] = legacy_test_after
        report["passed"] = report.get("passed", False) and report["legacy_unchanged"]
        (out / "device.json").write_text(json.dumps(report, indent=2) + "\n")
    assert report["legacy_unchanged"], "Legacy app installation identity changed during the device gate"
    print("Mandatory device gate passed for " + ", ".join(report["variants"]) + "; optical acceptance remains separate")


if __name__ == "__main__":
    main()
