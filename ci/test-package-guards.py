#!/usr/bin/env python3
"""Inject real APK/graph violations into temporary copies and require precise failures."""
import importlib.util
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
import android_device_config
from android_device_config import android_sdk_paths, application_ids

spec = importlib.util.spec_from_file_location("package_check", Path(__file__).with_name("check-package.py"))
guard = importlib.util.module_from_spec(spec)
spec.loader.exec_module(guard)


def release_signature_checks(apk, work, apksigner):
    def sign(name, common_name):
        keystore = work / (name + ".p12")
        signed = work / (name + ".apk")
        subprocess.run(["keytool", "-genkeypair", "-keystore", str(keystore), "-storetype", "PKCS12",
                        "-storepass", "testonly", "-alias", "test", "-keyalg", "RSA", "-keysize", "2048",
                        "-dname", "CN=" + common_name, "-validity", "1"], check=True, capture_output=True)
        cert = subprocess.check_output(["keytool", "-exportcert", "-keystore", str(keystore),
                                        "-storepass", "testonly", "-alias", "test"])
        subprocess.run([str(apksigner), "sign", "--ks", str(keystore), "--ks-pass", "pass:testonly",
                        "--out", str(signed), str(apk)], check=True)
        return signed, hashlib.sha256(cert).hexdigest()

    signed, fingerprint = sign("signed-release-fixture", "Pigeon Signer Release Fixture")
    debug, debug_fingerprint = sign("signed-debug-fixture", "Android Debug")
    assert guard.check(signed, release_cert_sha256=fingerprint.upper())["signer_cert_sha256"] == fingerprint
    print("PASS release signature: valid APK with the explicitly approved certificate")
    tampered = work / "tampered.apk"
    shutil.copyfile(signed, tampered)
    with zipfile.ZipFile(tampered, "a") as bundle:
        bundle.writestr("assets/modified-after-signing", b"public test data")
    for candidate, expected_fingerprint, message in [
        (signed, "00" * 32, "does not match the approved certificate"),
        (signed, "invalid", "must be 64 hexadecimal characters"),
        (debug, debug_fingerprint, "Debug signing certificate"),
        (apk, fingerprint, "APK signature verification failed"),
        (tampered, fingerprint, "APK signature verification failed"),
    ]:
        try:
            guard.check(candidate, release_cert_sha256=expected_fingerprint)
        except ValueError as error:
            assert message in str(error), str(error)
            print("PASS negative release signature: " + candidate.name + " -> " + str(error))
        else:
            raise AssertionError("Invalid release APK accepted: " + candidate.name)


def locale_metadata_checks(work, sdk_paths):
    aapt2 = sdk_paths["aapt2"]
    aapt = sdk_paths["aapt"]
    android_jar = sdk_paths["android_jar"]
    android_namespace = "http://schemas.android.com/apk/res/android"

    def build(name, tags, default_locale="en", include_test_marker=False):
        fixture = work / ("locale-" + name)
        resources = fixture / "res"
        xml_dir = resources / "xml"
        xml_dir.mkdir(parents=True)
        default_attribute = "" if default_locale is None else f' android:defaultLocale="{default_locale}"'
        locales = "".join(f'<locale android:name="{tag}"/>' for tag in tags)
        (xml_dir / "locales_config.xml").write_text(
            f'<locale-config xmlns:android="{android_namespace}"{default_attribute}>{locales}</locale-config>',
            encoding="utf-8",
        )
        if include_test_marker:
            values_dir = resources / "values"
            values_dir.mkdir()
            (values_dir / "strings.xml").write_text(
                '<resources><string name="test_locale_fixture_title">Check the card</string></resources>',
                encoding="utf-8",
            )
        manifest = fixture / "AndroidManifest.xml"
        manifest.write_text(
            f'<manifest xmlns:android="{android_namespace}" package="org.oms.signer.locale.fixture">'
            '<application android:localeConfig="@xml/locales_config"/></manifest>',
            encoding="utf-8",
        )
        compiled = fixture / "resources.zip"
        subprocess.run([str(aapt2), "compile", "--dir", str(resources), "-o", str(compiled)],
                       check=True, capture_output=True)
        apk = fixture / "fixture.apk"
        subprocess.run([str(aapt2), "link", "-I", str(android_jar), "-R", str(compiled),
                        "--manifest", str(manifest), "-o", str(apk), "--min-sdk-version", "26",
                        "--target-sdk-version", "36", "--auto-add-overlay"], check=True, capture_output=True)
        manifest_dump = subprocess.check_output(
            [str(aapt), "dump", "xmltree", str(apk), "AndroidManifest.xml"], text=True,
        )
        return apk, manifest_dump

    def reject(label, tags, expected, default_locale="en", include_test_marker=False):
        apk, manifest_dump = build(label, tags, default_locale, include_test_marker)
        try:
            guard.check_apk_locale_metadata(apk, aapt2, manifest_dump, ["en", "zh-Hans"])
        except ValueError as error:
            assert expected in str(error), (label, str(error))
            print("PASS negative locale metadata: " + label + " -> " + str(error))
        else:
            raise AssertionError("Invalid locale metadata accepted: " + label)

    valid, manifest_dump = build("valid", ["en", "zh-Hans"])
    assert guard.check_apk_locale_metadata(valid, aapt2, manifest_dump, ["en", "zh-Hans"]) == ["en", "zh-Hans"]
    print("PASS locale metadata: AAPT2 fixture matches English and Simplified Chinese")
    reject("missing-language", ["en"], "missing ['zh-Hans']")
    reject("extra-language", ["en", "zh-Hans", "fr"], "extra ['fr']")
    reject("wrong-language", ["en", "de"], "missing ['zh-Hans'], extra ['de']")
    reject("missing-default-locale", ["en", "zh-Hans"], "defaultLocale must be en", default_locale=None)
    reject("wrong-default-locale", ["en", "zh-Hans"], "defaultLocale must be en", default_locale="fr")
    malformed_tree = '  E: locale-config (line=1)\n      E: group (line=2)\n        E: locale (line=3)\n'
    try:
        guard._locale_config_tags(malformed_tree)
    except ValueError as error:
        assert "only direct <locale> children" in str(error), str(error)
        print("PASS negative locale metadata: nested elements rejected")
    else:
        raise AssertionError("Nested locale elements were accepted")
    reject("test-resource-leak", ["en", "zh-Hans"], "AndroidTest locale fixture leaked",
           include_test_marker=True)


def main():
    apk = Path(sys.argv[1]).resolve()
    guard.check(apk)
    application_id, _ = application_ids()
    with tempfile.TemporaryDirectory(prefix="oms-package-negative-") as temporary:
        work = Path(temporary)
        sdk_paths = android_sdk_paths()
        toolchain = json.loads((guard.ROOT / "ci/toolchain.json").read_text())
        sdk = Path(os.environ["ANDROID_HOME"])
        assert sdk_paths == {
            "aapt": sdk / "build-tools" / toolchain["build_tools"] / "aapt",
            "aapt2": sdk / "build-tools" / toolchain["build_tools"] / "aapt2",
            "apksigner": sdk / "build-tools" / toolchain["build_tools"] / "apksigner",
            "zipalign": sdk / "build-tools" / toolchain["build_tools"] / "zipalign",
            "android_jar": sdk / "platforms" / ("android-" + toolchain["compile_sdk"]) / "android.jar",
        }
        print("PASS config: Android SDK paths follow toolchain.json")
        release_signature_checks(apk, work, sdk_paths["apksigner"])
        invalid_config = work / "invalid-config"
        (invalid_config / "ci").mkdir(parents=True)
        (invalid_config / "ci/android-package-id.txt").write_text("org.oms.signer-")
        original_config_root = android_device_config.ROOT
        android_device_config.ROOT = invalid_config
        try:
            try:
                application_ids()
            except ValueError as error:
                assert "Invalid Android application ID" in str(error), str(error)
                print("PASS negative config: invalid Android application ID rejected")
            else:
                raise AssertionError("Invalid Android application ID was accepted")
        finally:
            android_device_config.ROOT = original_config_root
        with zipfile.ZipFile(apk) as bundle:
            original = {name: bundle.read(name) for name in bundle.namelist()}

        def reject(label, changes, expected):
            candidate = work / (label + ".apk")
            entries = dict(original)
            entries.update(changes)
            with zipfile.ZipFile(candidate, "w") as bundle:
                for name, data in entries.items():
                    if data is not None:
                        bundle.writestr(name, data)
            try:
                guard.check(candidate)
            except ValueError as error:
                assert expected in str(error), (label, str(error))
                print("PASS negative: " + label + " -> " + str(error))
            else:
                raise AssertionError("Violation accepted: " + label)

        for label, package_name, permission, backup, nfc_required, expected in [
            ("legacy-package", "org.oms.signer", "", "false", "false", "Unexpected release application ID"),
            ("retired-package", "org.oms.signer.redesign", "", "false", "false", "Unexpected release application ID"),
            ("missing-overlay-protection", application_id, None, "false", "false", "Unexpected release permissions"),
            ("draw-overlays", application_id, '<uses-permission android:name="android.permission.SYSTEM_ALERT_WINDOW"/>', "false", "false", "Unexpected release permissions"),
            ("internet", application_id, '<uses-permission android:name="android.permission.INTERNET"/>', "false", "false", "Unexpected release permissions"),
            ("backup", application_id, "", "true", "false", "Backup must explicitly be disabled"),
            ("required-nfc", application_id, "", "false", "true", "NFC feature must be declared optional"),
        ]:
            # None omits the required protection permission; other cases add to the exact baseline.
            if permission is None:
                permission = ""
            else:
                permission += '<uses-permission android:name="android.permission.HIDE_OVERLAY_WINDOWS"/>'
            manifest = work / "AndroidManifest.xml"
            manifest.write_text('<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="' + package_name + '">'
                                '<uses-permission android:name="android.permission.CAMERA"/>'
                                '<uses-permission android:name="android.permission.NFC"/>'
                                '<uses-permission android:name="android.permission.USE_BIOMETRIC"/>'
                                '<uses-permission android:name="' + application_id + '.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"/>'
                                '<uses-feature android:name="android.hardware.nfc" android:required="' + nfc_required + '"/>'
                                + permission + '<application android:allowBackup="' + backup + '" android:fullBackupContent="false"/></manifest>')
            compiled = work / (label + "-manifest.apk")
            subprocess.run([str(sdk_paths["aapt2"]), "link", "-I", str(sdk_paths["android_jar"]),
                            "--manifest", str(manifest), "-o", str(compiled), "--min-sdk-version", "26", "--target-sdk-version", "36"], check=True)
            with zipfile.ZipFile(compiled) as bundle:
                reject(label, {"AndroidManifest.xml": bundle.read("AndroidManifest.xml")}, expected)
        acceptance_manifest = work / "acceptance.xml"
        acceptance_manifest.write_text(
            '<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="' + application_id +
            '" android:versionCode="1" android:versionName="0.1.0-keycard-bip86-acceptance">'
            '<application android:allowBackup="false" android:fullBackupContent="false"/></manifest>'
        )
        acceptance = work / "acceptance-manifest.apk"
        subprocess.run([str(sdk_paths["aapt2"]), "link", "-I", str(sdk_paths["android_jar"]),
                        "--manifest", str(acceptance_manifest), "-o", str(acceptance),
                        "--min-sdk-version", "26", "--target-sdk-version", "36"], check=True)
        with zipfile.ZipFile(acceptance) as bundle:
            reject("keycard-acceptance", {"AndroidManifest.xml": bundle.read("AndroidManifest.xml")},
                   "Keycard BIP86 acceptance build cannot be a release candidate")
        acceptance_manifest.write_text(acceptance_manifest.read_text().replace("0.1.0-keycard-bip86-acceptance", "0.1.0-release-test"))
        subprocess.run([str(sdk_paths["aapt2"]), "link", "-I", str(sdk_paths["android_jar"]),
                        "--manifest", str(acceptance_manifest), "-o", str(acceptance),
                        "--min-sdk-version", "26", "--target-sdk-version", "36"], check=True)
        with zipfile.ZipFile(acceptance) as bundle:
            reject("internal-release-test", {"AndroidManifest.xml": bundle.read("AndroidManifest.xml")},
                   "Internal Release test build cannot be a release candidate")
        missing_rules_manifest = work / "missing-rules.xml"
        missing_rules_manifest.write_text(
            '<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="' + application_id + '">'
            '<uses-permission android:name="android.permission.CAMERA"/>'
            '<uses-permission android:name="android.permission.NFC"/>'
            '<uses-permission android:name="android.permission.USE_BIOMETRIC"/>'
            '<uses-permission android:name="android.permission.HIDE_OVERLAY_WINDOWS"/>'
            '<uses-permission android:name="' + application_id + '.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"/>'
            '<uses-feature android:name="android.hardware.nfc" android:required="false"/>'
            '<application android:allowBackup="false" android:fullBackupContent="false">'
            '<activity android:name="org.oms.signer.SessionActivity" android:exported="false"/>'
            '</application></manifest>'
        )
        missing_rules_apk = work / "missing-rules-manifest.apk"
        subprocess.run([str(sdk_paths["aapt2"]), "link", "-I", str(sdk_paths["android_jar"]),
                        "--manifest", str(missing_rules_manifest), "-o", str(missing_rules_apk),
                        "--min-sdk-version", "26", "--target-sdk-version", "36"], check=True)
        with zipfile.ZipFile(missing_rules_apk) as bundle:
            reject("missing-data-extraction-rules", {"AndroidManifest.xml": bundle.read("AndroidManifest.xml")},
                   "Data extraction rules must be configured")
        rules_res = work / "rules-res/xml"
        rules_res.mkdir(parents=True)
        (rules_res / "data_extraction_rules.xml").write_text("<data-extraction-rules/>")
        rules_flat = work / "rules.zip"
        subprocess.run([str(sdk_paths["aapt2"]), "compile", "--dir", str(work / "rules-res"), "-o", str(rules_flat)], check=True)
        exported_session_manifest = work / "exported-session.xml"
        exported_session_manifest.write_text(
            '<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="' + application_id + '">'
            '<uses-permission android:name="android.permission.CAMERA"/>'
            '<uses-permission android:name="android.permission.NFC"/>'
            '<uses-permission android:name="android.permission.USE_BIOMETRIC"/>'
            '<uses-permission android:name="android.permission.HIDE_OVERLAY_WINDOWS"/>'
            '<uses-permission android:name="' + application_id + '.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"/>'
            '<uses-feature android:name="android.hardware.nfc" android:required="false"/>'
            '<application android:allowBackup="false" android:fullBackupContent="false" android:dataExtractionRules="@xml/data_extraction_rules">'
            '<activity android:name="org.oms.signer.SessionActivity" android:exported="true"/>'
            '</application></manifest>'
        )
        session_template = exported_session_manifest.read_text()
        for label, activity, exported in [
            ("exported-session-activity", "org.oms.signer.SessionActivity", "true"),
            ("wrong-session-class", application_id + ".SessionActivity", "false"),
        ]:
            exported_session_manifest.write_text(
                session_template.replace("org.oms.signer.SessionActivity", activity)
                .replace('android:exported="true"', f'android:exported="{exported}"')
            )
            candidate = work / (label + "-manifest.apk")
            subprocess.run([str(sdk_paths["aapt2"]), "link", "-I", str(sdk_paths["android_jar"]),
                            "-R", str(rules_flat), "--manifest", str(exported_session_manifest), "-o", str(candidate),
                            "--min-sdk-version", "26", "--target-sdk-version", "36"], check=True)
            with zipfile.ZipFile(candidate) as bundle:
                reject(label, {"AndroidManifest.xml": bundle.read("AndroidManifest.xml")},
                       "SessionActivity must not be exported")
        reject("fixture", {"assets/reviews.bin": b"public test fixture"}, "Unapproved asset/fixture")
        reject("fixture-in-license-folder", {"assets/licenses/reviews.bin": b"public test fixture"}, "Unapproved license asset")
        library = "lib/arm64-v8a/liboms_ffi.so"
        reject("native-test-seed", {library: original[library] + b"abandon " * 11 + b"about"}, "Forbidden test marker")
        reject("native-test-seed-signer", {library: original[library] + b"TestSeedSigner"}, "Forbidden test marker")
        reject("native-test-entropy", {library: original[library] + bytes.fromhex("9e885d952ad362caeb4efe34a8e91bd2")}, "Forbidden test marker")
        reject("missing-jna", {"lib/x86_64/libjnidispatch.so": None}, "Native/JNA libraries differ")
        reject("missing-license", {"assets/licenses/upstream/libffi.txt": b""}, "Missing license notice")
        index_name = "assets/licenses/index.json"
        index = json.loads(original[index_name])
        missing_rust = dict(index, rust=[p for p in index["rust"] if p["crate"] != "oms-ffi"])
        reject("missing-rust-license-entry", {index_name: json.dumps(missing_rust).encode()}, "Rust dependency missing from license inventory")
        missing_jna = dict(index, maven=[p for p in index["maven"] if not p["artifact"].startswith("net.java.dev.jna:jna:")])
        reject("missing-maven-license-entry", {index_name: json.dumps(missing_jna).encode()}, "Runtime dependency missing from license inventory")
        root = guard.ROOT
        isolated = work / "graph"
        isolated.mkdir()
        for name in ("Cargo.toml", "Cargo.lock", "rust-toolchain.toml"):
            shutil.copy2(root / name, isolated / name)
        shutil.copytree(root / "crates", isolated / "crates")
        for name in (
            "ci/check-localization.py",
            "app-android/build.gradle.kts",
            "app-android/src/main/AndroidManifest.xml",
            "app-android/src/main/java/org/oms/signer/i18n/AppLanguage.kt",
            "app-android/src/main/res/resources.properties",
        ):
            destination = isolated / name
            destination.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(root / name, destination)
        shutil.copytree(root / "app-android/src/androidTest/res", isolated / "app-android/src/androidTest/res")
        manifest = isolated / "crates/oms-ffi/Cargo.toml"
        original_manifest = manifest.read_text()
        cli_manifest = isolated / "crates/oms-cli/Cargo.toml"
        original_cli_manifest = cli_manifest.read_text()
        assert "oms-ffi.workspace = true\n" in original_cli_manifest
        guard.ROOT = isolated
        try:
            for label, dependency in [
                ("testing-backend", 'oms-signer-seed-testing = { path = "../oms-signer-seed-testing" }'),
                ("pcsc-backend", 'oms-pcsc = { path = "../oms-pcsc" }'),
                ("cli", 'oms-cli = { path = "../oms-cli" }'),
            ]:
                manifest.write_text(original_manifest.replace("[dependencies]", "[dependencies]\n" + dependency, 1))
                # oms-cli may depend on oms-ffi (A-072); drop that edge so the reverse injection is not a cycle.
                cli_manifest.write_text(original_cli_manifest.replace("oms-ffi.workspace = true\n", "", 1)
                                        if label == "cli" else original_cli_manifest)
                subprocess.run(["cargo", "generate-lockfile", "--offline"], cwd=isolated, check=True)
                reject(label, {}, "Forbidden crate in normal release graph")
        finally:
            guard.ROOT = root
        # A missing device must fail before any build, install, or instrumentation.
        tools = work / "no-device-bin"
        tools.mkdir()
        fake_adb = tools / "adb"
        fake_adb.write_text('#!/bin/sh\nprintf "%s\\n" "$*" >> "$OMS_ADB_TRACE"\nexit 1\n')
        fake_adb.chmod(0o755)
        trace = work / "adb-trace.txt"
        env = dict(os.environ, PATH=str(tools) + os.pathsep + os.environ["PATH"], OMS_ADB_TRACE=str(trace))
        result = subprocess.run([sys.executable, str(root / "ci/check-android-device.py"), "--out", str(work / "no-device-report")],
                                env=env, capture_output=True, text=True)
        assert result.returncode != 0 and trace.read_text().splitlines() == ["-d get-state"], "Missing device was skipped"
        print("PASS negative: no authorized USB device -> gate failed before build/install")
        locale_metadata_checks(work, sdk_paths)
    print("All package negative checks passed")


if __name__ == "__main__":
    main()
