#!/usr/bin/env python3
"""Run the public optical workbench only against its exact recorded APK pair."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess

ROOT = Path(__file__).resolve().parent.parent


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mode", choices=("scan", "play", "check", "check-scan"), required=True)
    parser.add_argument("--case", choices=("test_bbqr_psbt_p2wsh_qr", "test_large_multipart_bbqr_psbt_qr"),
                        default="test_bbqr_psbt_p2wsh_qr")
    parser.add_argument("--density", type=int, choices=(10, 30, 120), default=30)
    args = parser.parse_args()
    apks = json.loads((ROOT / "docs/reports/evidence/stage3-acceptance-prep/companion.json").read_text())["apks"]
    adb = ["adb", "-d"]
    for package, suffix in (("org.oms.signer", "debug.apk"), ("org.oms.signer.test", "debug-androidTest.apk")):
        expected = next(value for path, value in apks.items() if path.endswith(suffix))
        installed = subprocess.check_output(adb + ["shell", "pm", "path", package], text=True).strip()
        if not installed.startswith("package:/data/app/") or "\n" in installed:
            raise SystemExit("Expected one installed base APK for " + package)
        path = installed.removeprefix("package:")
        if re.fullmatch(r"/data/app/[A-Za-z0-9_./~+=-]+/base\.apk", path) is None:
            raise SystemExit("Unexpected installed APK path")
        actual = hashlib.sha256(subprocess.check_output(adb + ["exec-out", "cat", path])).hexdigest()
        if actual != expected:
            raise SystemExit("APK pair mismatch before instrumentation: " + package
                             + "; install the recorded debug companion and its test APK")
    command = adb + ["shell", "am", "instrument", "-w", "-e", "suite", "optical", "-e", "mode", args.mode,
                     "-e", "case", args.case, "-e", "density", str(args.density),
                     "org.oms.signer.test/org.oms.signer.BindingInstrumentation"]
    process = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    lines = []
    try:
        for line in process.stdout:
            print(line, end="", flush=True)
            lines.append(line)
        code = process.wait(timeout=10)
    except BaseException:
        process.terminate()
        process.wait(timeout=10)
        raise
    output = "".join(lines)
    if code or "INSTRUMENTATION_CODE: -1" not in output or "result=FAIL:" in output:
        raise SystemExit("Workbench did not exit normally; retain this attempt's log")


if __name__ == "__main__":
    main()
