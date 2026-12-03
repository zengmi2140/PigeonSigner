#!/usr/bin/env python3
"""Inspect a release APK and verify the approved signer for public distribution."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import struct
import subprocess
import sys
import zipfile

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "ci"))
from android_device_config import RELEASE_TEST_VERSION_SUFFIX, android_sdk_paths, application_ids

ABIS = {"arm64-v8a": 183, "x86_64": 62}
LIBRARIES = {"liboms_ffi.so", "libjnidispatch.so", "libzxingcpp_android.so",
             "libandroidx.graphics.path.so", "libimage_processing_util_jni.so", "libsurface_util_jni.so"}
FORBIDDEN = [b"abandon " * 11 + b"about", b"oms-signer-seed-testing", b"oms_signer_seed_testing",
             b"SeedEntry", b"SeedSigner", b"TestSeedSigner",
             b"FaultInjectingSigner", b"fail_at", b"BindingInstrumentation", b"LifecycleUiChecks",
             b"trezor-english-12", bytes.fromhex("9e885d952ad362caeb4efe34a8e91bd2")]
FORBIDDEN_RELEASE_CRATES = {"oms-signer-seed-testing", "oms-pcsc", "oms-cli"}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def check_release_signature(apk, apksigner, expected_fingerprint):
    require(re.fullmatch(r"[0-9a-fA-F]{64}", expected_fingerprint),
            "Approved release certificate SHA-256 must be 64 hexadecimal characters")
    result = subprocess.run([str(apksigner), "verify", "--verbose", "--print-certs", str(apk)],
                            capture_output=True, text=True)
    require(result.returncode == 0, "APK signature verification failed: " + result.stderr.strip())
    require(re.search(r"(?m)^Verified using v(?:2|3(?:\.1)?) scheme .*: true$", result.stdout),
            "Release APK must have a verified v2 or v3 signature")
    fingerprints = re.findall(r"(?m)^Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]{64})$", result.stdout)
    identities = re.findall(r"(?m)^Signer #\d+ certificate DN: (.+)$", result.stdout)
    require(len(fingerprints) == len(identities) == 1, "Release APK must have exactly one signing certificate")
    require(not re.search(r"(?:^|,\s*)CN=Android Debug(?:,|$)", identities[0], re.IGNORECASE),
            "Debug signing certificate cannot be used for release")
    fingerprint = fingerprints[0].lower()
    require(fingerprint == expected_fingerprint.lower(), "Release APK signer does not match the approved certificate")
    return fingerprint


def check(apk, release_cert_sha256=None):
    sdk_paths = android_sdk_paths()
    aapt = sdk_paths["aapt"]
    badging = subprocess.check_output([str(aapt), "dump", "badging", str(apk)], text=True)
    manifest = subprocess.check_output([str(aapt), "dump", "xmltree", str(apk), "AndroidManifest.xml"], text=True)
    application_id, _ = application_ids()
    package_name = re.search(r"(?m)^package: name='([^']+)'", badging)
    require(package_name is not None and package_name.group(1) == application_id,
            "Unexpected release application ID: " + (package_name.group(1) if package_name else "missing"))
    require("keycard-bip86-acceptance" not in badging, "Keycard BIP86 acceptance build cannot be a release candidate")
    require(RELEASE_TEST_VERSION_SUFFIX not in badging, "Internal Release test build cannot be a release candidate")
    signature = {}
    if release_cert_sha256 is not None:
        signature["signer_cert_sha256"] = check_release_signature(apk, sdk_paths["apksigner"], release_cert_sha256)
    permissions = re.findall(r"uses-permission(?:-sdk-\d+)?: name='([^']+)'", badging)
    expected_permissions = {
        "android.permission.CAMERA",
        "android.permission.NFC",
        "android.permission.USE_BIOMETRIC",
        application_id + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
    }
    require(set(permissions) == expected_permissions,
            "Unexpected release permissions: " + repr(permissions))
    nfc_features = []
    for block in re.findall(r"(?m)^\s*E: uses-feature[^\n]*\n((?:\s+A: [^\n]*\n)*)", manifest):
        if '"android.hardware.nfc"' in block:
            nfc_features.append(block)
    require(len(nfc_features) == 1 and
            re.search(r"android:required[^\n]*\(type 0x12\)0x0", nfc_features[0]),
            "NFC feature must be declared optional")
    application = re.search(r"(?m)^( *)E: application[^\n]*\n((?:\1  A:[^\n]*\n)*)", manifest)
    require(application is not None, "Missing application in merged Manifest")
    attributes = application.group(2)
    require(re.search(r"android:allowBackup[^\n]*\(type 0x12\)0x0", attributes), "Backup must explicitly be disabled")
    require(re.search(r"android:fullBackupContent[^\n]*\(type 0x12\)0x0", attributes), "Full backup must be disabled")
    require(not re.search(r"android:debuggable[^\n]*\(type 0x12\)0xffffffff", attributes), "Release is debuggable")
    require(re.search(r"android:dataExtractionRules\b", attributes), "Data extraction rules must be configured")
    session_name_pattern = rf'android:name[^\n]*"(?:{re.escape(application_id)})?\.SessionActivity"'
    session_activities = [
        block
        for _, block in re.findall(r"(?m)^( *)E: activity[^\n]*\n((?:\1  [^\n]*\n)*)", manifest)
        if re.search(session_name_pattern, block)
    ]
    require(len(session_activities) == 1 and
            re.search(r"android:exported[^\n]*\(type 0x12\)0x0", session_activities[0]),
            "SessionActivity must not be exported")
    normal_crates = set()
    for target in ("aarch64-linux-android", "x86_64-linux-android"):
        tree = subprocess.check_output(["cargo", "tree", "--locked", "--offline", "-p", "oms-ffi", "--edges", "normal",
                                        "--target", target, "--prefix", "none", "--format", "{p}"], cwd=ROOT, text=True)
        present = FORBIDDEN_RELEASE_CRATES.intersection(line.split()[0] for line in tree.splitlines())
        require(not present, "Forbidden crate in normal release graph: " + target + ": " + repr(sorted(present)))
        normal_crates.update((line.split()[0], line.split()[1][1:]) for line in tree.splitlines())
    entries = {}
    native = {}
    with zipfile.ZipFile(apk) as bundle:
        names = bundle.namelist()
        require(len(names) == len(set(names)), "Duplicate APK entries")
        require(any(re.fullmatch(r"classes\d*\.dex", n) for n in names), "Missing release DEX")
        for name in names:
            data = bundle.read(name)
            entries[name] = hashlib.sha256(data).hexdigest()
            if name.startswith("assets/"):
                require(name in ("assets/bip39-english.txt", "assets/dexopt/baseline.prof", "assets/dexopt/baseline.profm") or name.startswith("assets/licenses/"),
                        "Unapproved asset/fixture: " + name)
            if name.endswith((".dex", ".so")):
                for marker in FORBIDDEN:
                    require(marker not in data, "Forbidden test marker in " + name + ": " + repr(marker))
            if name.endswith(".so"):
                parts = name.split("/")
                require(len(parts) == 3 and parts[0] == "lib" and parts[1] in ABIS, "Unexpected native ABI: " + name)
                require(data[:6] == b"\x7fELF\x02\x01", "Native library is not little-endian ELF64: " + name)
                require(struct.unpack_from("<H", data, 18)[0] == ABIS[parts[1]], "Wrong ELF machine: " + name)
                phoff = struct.unpack_from("<Q", data, 32)[0]
                phsize, phcount = struct.unpack_from("<HH", data, 54)
                for number in range(phcount):
                    header = phoff + phsize * number
                    if struct.unpack_from("<I", data, header)[0] == 1:
                        require(struct.unpack_from("<Q", data, header + 48)[0] >= 16384,
                                "Native LOAD segment is not 16 KiB aligned: " + name)
                native.setdefault(parts[1], set()).add(parts[2])
        require(native == {abi: LIBRARIES for abi in ABIS}, "Native/JNA libraries differ: " + repr(native))
        index = json.loads(bundle.read("assets/licenses/index.json"))
        require(len(index["rust"]) >= 100 and len(index["maven"]) >= 100, "Incomplete license inventory")
        recorded_crates = {(p["crate"], p["version"]) for p in index["rust"]}
        require(normal_crates <= recorded_crates, "Rust dependency missing from license inventory: " + repr(sorted(normal_crates - recorded_crates)))
        runtime = json.loads((ROOT / "app-android/build/reports/runtime-coordinates.json").read_text())
        approved = {p["artifact"] for p in index["maven"]}
        require(set(runtime) <= approved, "Runtime dependency missing from license inventory: " + repr(sorted(set(runtime) - approved)))
        for package in index["rust"] + index["maven"]:
            for notice in package["notices"]:
                data = bundle.read("assets/licenses/" + notice)
                require(hashlib.sha256(data).hexdigest() == Path(notice).stem, "License text hash mismatch")
        for notice in index["additional_notices"] + [index["apache_license"]]:
            require(len(bundle.read("assets/licenses/" + notice)) > 100, "Missing license notice: " + notice)
        expected_notices = {"assets/licenses/index.json", "assets/licenses/bip39-wordlist.txt"}
        for package in index["rust"] + index["maven"]:
            expected_notices.update("assets/licenses/" + notice for notice in package["notices"])
        provenance = json.loads((ROOT / "ci/data/licenses/license-sources.json").read_text())
        for source in provenance:
            name = "assets/" + source["file"].split("/assets/", 1)[1]
            expected_notices.add(name)
            require(hashlib.sha256(bundle.read(name)).hexdigest() == source["sha256"], "Upstream license differs: " + name)
        require({name for name in names if name.startswith("assets/licenses/")} == expected_notices,
                "Unapproved license asset or missing notice")
    subprocess.run([str(sdk_paths["zipalign"]), "-c", "-P", "16", "4", str(apk)], check=True)
    return {"apk_sha256": hashlib.sha256(apk.read_bytes()).hexdigest(), "permissions": permissions,
            "entries": dict(sorted(entries.items())), "native": {k: sorted(v) for k, v in native.items()},
            "rust_license_count": len(index["rust"]), "maven_license_count": len(index["maven"]),
            "rust_normal_count": len(normal_crates), "maven_runtime_count": len(runtime), **signature}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--out", type=Path)
    parser.add_argument("--release-cert-sha256", help="Verify the final APK against the approved release certificate")
    args = parser.parse_args()
    try:
        result = check(args.apk.resolve(), release_cert_sha256=args.release_cert_sha256)
    except (ValueError, KeyError, OSError, struct.error, zipfile.BadZipFile, subprocess.CalledProcessError) as error:
        print("FAIL: " + str(error), file=sys.stderr)
        return 1
    if args.out:
        args.out.parent.mkdir(parents=True, exist_ok=True)
        args.out.write_text(json.dumps(result, indent=2) + "\n")
    checks = "Release signature and package" if args.release_cert_sha256 is not None else "Package content"
    print(checks + " checks passed: " + result["apk_sha256"])
    return 0


if __name__ == "__main__":
    sys.exit(main())
