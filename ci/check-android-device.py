#!/usr/bin/env python3
"""Mandatory connected-device gate; absence/unauthorized devices are failures."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import time
import zipfile

ROOT = Path(__file__).resolve().parent.parent


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def payload(path):
    with zipfile.ZipFile(path) as bundle:
        return {name: hashlib.sha256(bundle.read(name)).hexdigest() for name in bundle.namelist()
                if not (name == "META-INF/MANIFEST.MF" or (name.startswith("META-INF/") and name.endswith((".RSA", ".DSA", ".EC", ".SF"))))}


def git_evidence():
    commit = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    status = subprocess.check_output(["git", "status", "--porcelain=v1"], cwd=ROOT, text=True)
    diff = subprocess.check_output(["git", "diff", "--binary", "HEAD"], cwd=ROOT)
    return {"commit": commit, "working_tree_paths": [line[3:] for line in status.splitlines()],
            "working_tree_diff_sha256": hashlib.sha256(diff).hexdigest()}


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
    unsigned = ROOT / "app-android/build/outputs/apk/release/PigeonSigner-release-unsigned.apk"
    assert unsigned.is_file(), "Run check-android.sh first to produce the unsigned candidate"
    candidate_payload = payload(unsigned)
    report["unsigned_apk_sha256"] = sha(unsigned)

    def run(command, name, timeout=600):
        log = out / (name + ".log")
        with log.open("w") as stream:
            subprocess.run(command, cwd=ROOT, stdout=stream, stderr=subprocess.STDOUT, check=True, timeout=timeout)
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
            if variant == "release":
                assert payload(apk) == candidate_payload, "Signed device release differs from unsigned candidate payload"
            run(adb + ["install", "-r", str(apk)], variant + "-install")
            run(adb + ["install", "-r", str(test_apk)], variant + "-install-test")
            binding = run(adb + ["shell", "am", "instrument", "-w", "org.oms.signer.test/org.oms.signer.BindingInstrumentation"], variant + "-binding", 180)
            content = binding.read_text()
            assert "INSTRUMENTATION_RESULT: result=PASS:" in content and "INSTRUMENTATION_CODE: -1" in content and "result=FAIL" not in content
            card = run(adb + ["shell", "am", "instrument", "-w", "-e", "suite", "card",
                              "org.oms.signer.test/org.oms.signer.BindingInstrumentation"], variant + "-card")
            card_content = card.read_text()
            assert "PASS: card FFI error mapping" in card_content and "INSTRUMENTATION_CODE: -1" in card_content and "result=FAIL" not in card_content
            logs = []
            for suite, case in (("camera", "0"), ("account", "0"), ("review", "0"), ("signing", "0"), ("signing", "1"), ("cardinit", "0"), ("cardinit", "1"), ("cardreset", "0"), ("cardreset", "1"), ("cardreset", "2")):
                logs.append(run(["python3", "ci/check-host-process.py", suite, case], variant + "-" + suite + "-" + case, 180))
            cases = [(phase, "retain") for phase in range(5)] + [(phase, event) for phase in (0, 1, 2, 4, 5, 6) for event in ("home", "shade", "recents", "screen-off", "recreate")]
            cases += [(phase, "kill") for phase in range(5)] + [(3, "sign-cancel"), (3, "sign-background")]
            cases += [(7, event) for event in ("home", "shade", "recents", "screen-off", "recreate", "kill")]
            cases += [(0, "card-pending"), (0, "entry"), (0, "permissions")] + [(phase, "quick-return") for phase in (0, 1, 2, 4, 5)]
            cases.sort(key=lambda case: case[1] == "screen-off")
            for phase, operation in cases:
                run(["python3", "ci/check-product-lifecycle.py", "--phase", str(phase), "--operation", operation],
                    variant + "-lifecycle-" + str(phase) + "-" + operation, 200)
            run(["python3", "ci/check-signing-exports.py", "--out", str(out / (variant + "-core.json"))]
                + [str(path) for path in logs if "-signing-" in path.name], variant + "-core", 180)
            report["variants"][variant] = {"apk_sha256": sha(apk), "test_apk_sha256": sha(test_apk),
                                            "lifecycle_cases": len(cases), "passed": True}
            print("PASS device: " + variant, flush=True)
        report["passed"] = True
        (out / "device.json").write_text(json.dumps(report, indent=2) + "\n")
    finally:
        subprocess.run(adb + ["shell", "am", "force-stop", "org.oms.signer"], check=True)
    print("Mandatory device gate passed for " + ", ".join(report["variants"]) + "; optical acceptance remains separate")


if __name__ == "__main__":
    main()
