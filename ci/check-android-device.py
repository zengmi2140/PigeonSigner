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
from android_device_config import (RELEASE_TEST_VERSION_SUFFIX, android_sdk_paths, application_ids,
                                  instrumentation_component, instrumentation_info, package_id_from_apk)


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def release_payload(path):
    with zipfile.ZipFile(path) as bundle:
        names = bundle.namelist()
        assert len(names) == len(set(names)), "Duplicate entries in " + str(path)
        assert any(re.fullmatch(r"classes\d*\.dex", name) for name in names), "Missing DEX in " + str(path)
        return {name: hashlib.sha256(bundle.read(name)).hexdigest() for name in names
                if name not in ("AndroidManifest.xml", "assets/dexopt/baseline.prof", "assets/dexopt/baseline.profm")
                and not re.fullmatch(r"classes\d*\.dex|META-INF/(?:MANIFEST\.MF|[^/]+\.(?:RSA|DSA|EC|SF))", name)}


def release_manifest(path, *, test_build=False):
    aapt = android_sdk_paths()["aapt"]
    manifest = subprocess.check_output([str(aapt), "dump", "xmltree", str(path), "AndroidManifest.xml"], text=True)
    if test_build:
        version = re.search(r'^\s*A: android:versionName\([^\r\n]+$', manifest, re.M)
        assert version and (RELEASE_TEST_VERSION_SUFFIX + '"') in version[0], "Missing internal Release test version suffix"
        manifest = manifest[:version.start()] + version[0].replace(RELEASE_TEST_VERSION_SUFFIX + '"', '"') + manifest[version.end():]
    return manifest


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
    toolchain = json.loads((ROOT / "ci/toolchain.json").read_text())
    gradle = os.environ.get("OMS_GRADLE", str(Path.home() / ".local/share/oms-dev" /
                                               ("gradle-" + toolchain["gradle"] + "/bin/gradle")))
    assert os.access(gradle, os.X_OK), "Gradle not found at %s; set OMS_GRADLE (see docs/development/快速开始.md)" % gradle
    report = {"device": serial, "model": subprocess.check_output(adb + ["shell", "getprop", "ro.product.model"], text=True).strip(),
              "android": subprocess.check_output(adb + ["shell", "getprop", "ro.build.version.release"], text=True).strip(),
              "git": git_evidence(), "variants": {}}
    application_id, test_application_id = application_ids()
    report["application_id"] = application_id
    report["test_application_id"] = test_application_id
    report["instrumentation_runner"] = "org.oms.signer.BindingInstrumentation"
    report["application_before"] = installed_package_snapshot(adb, application_id)
    unsigned = ROOT / "app-android/build/outputs/apk/release/PigeonSigner-release-unsigned.apk"
    assert unsigned.is_file(), "Run check-android.sh first to produce the unsigned candidate"
    if args.variant != "debug":
        candidate_payload = release_payload(unsigned)
        candidate_manifest = release_manifest(unsigned)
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
            assert package_id_from_apk(apk) == application_id, "Product APK does not use the configured application ID"
            assert package_id_from_apk(test_apk) == test_application_id, "Android test APK does not use the configured test application ID"
            assert instrumentation_info(test_apk) == ("org.oms.signer.BindingInstrumentation", application_id), \
                "Instrumentation runner must target the configured product APK"
            if variant == "release":
                assert release_payload(apk) == candidate_payload, "Internal Release differs outside signing and R8 outputs"
                assert release_manifest(apk, test_build=True) == candidate_manifest, "Internal Release manifest differs outside version suffix"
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
            # The slow ones need more than the default budget: seed import plus signing, or the
            # twelve-word backup entry, each take several minutes on a cold session process.
            slow = {"singlesig": 480, "multisig": 360, "keycardwallet": 360, "keycardcredentials": 300,
                    "keycardunknown": 420, "keycardmanage": 300}
            for suite, case in (("camera", "0"), ("account", "0"), ("review", "0"), ("signing", "0"), ("signing", "1"),
                    ("cardinit", "0"), ("cardinit", "1"), ("cardinit", "2"), ("cardinit", "3"), ("cardinit", "4"),
                    ("cardinit", "5"), ("cardinit", "6"), ("cardreset", "0"), ("cardreset", "1"), ("cardreset", "2"),
                    ("cardreset", "3"), ("singlesig", "3"), ("multisig", "0"), ("keycardwallet", "0"),
                    ("keycardcredentials", "0"), ("keycardunknown", "0"), ("keycardmanage", "0"),
                    ("keycardmanage", "1"), ("keycardmanage", "2")):
                logs.append(run(["python3", "ci/check-host-process.py", suite, case], variant + "-" + suite + "-" + case,
                    slow.get(suite, 180), device_env))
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
        report["application_after"] = installed_package_snapshot(adb, application_id)
        (out / "device.json").write_text(json.dumps(report, indent=2) + "\n")
    print("Mandatory device gate passed for " + ", ".join(report["variants"]) + "; optical acceptance remains separate")


if __name__ == "__main__":
    main()
