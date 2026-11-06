#!/usr/bin/env python3
"""Public APK seams for the fixed, temporary UI comparison identity (A-134)."""
import importlib.util
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parent.parent
spec = importlib.util.spec_from_file_location('ui_check', ROOT / 'ci/check-ui-comparison.py')
guard = importlib.util.module_from_spec(spec)
spec.loader.exec_module(guard)


def main():
    official, preview, test = (Path(x).resolve() for x in sys.argv[1:4])
    guard.release_guard.check(official)
    guard.check_pair(preview, test)
    with tempfile.TemporaryDirectory(prefix='oms-ui-comparison-negative-') as temporary:
        work = Path(temporary)

        def rejects(label, run, expected):
            try:
                run()
            except ValueError as error:
                assert expected in str(error), (label, str(error))
                print('PASS negative:', label, '->', error)
            else:
                raise AssertionError('Violation accepted: ' + label)

        rejects('preview-is-not-release', lambda: guard.release_guard.check(preview), 'Unexpected release application ID')
        rejects('official-is-not-preview', lambda: guard.check_pair(official, test), 'Unexpected comparison application ID')
        with zipfile.ZipFile(preview) as bundle:
            originals = {name: bundle.read(name) for name in bundle.namelist()}

        def candidate(label, changes):
            data = dict(originals)
            data.update(changes)
            path = work / (label + '.apk')
            with zipfile.ZipFile(path, 'w') as bundle:
                for name, value in data.items():
                    bundle.writestr(name, value)
            return path

        sdk = Path(os.environ['ANDROID_HOME'])
        for label, permission, backup, debuggable, expected in (
            ('internet', '<uses-permission android:name="android.permission.INTERNET"/>', 'false', 'true', 'Unexpected comparison permissions'),
            ('backup', '', 'true', 'true', 'Backup must explicitly be disabled'),
            ('not-debug', '', 'false', 'false', 'Comparison must be debuggable'),
        ):
            manifest = work / 'AndroidManifest.xml'
            manifest.write_text('<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="org.oms.signer.preview">'
                '<uses-permission android:name="android.permission.CAMERA"/>'
                '<uses-permission android:name="android.permission.NFC"/>'
                '<uses-permission android:name="org.oms.signer.preview.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"/>'
                '<uses-feature android:name="android.hardware.nfc" android:required="false"/>' + permission +
                '<application android:label="Pigeon Signer · UI 对照" android:allowBackup="' + backup + '" android:fullBackupContent="false" android:debuggable="' + debuggable + '"/></manifest>')
            compiled = work / (label + '-manifest.apk')
            subprocess.run([str(sdk / 'build-tools/35.0.0/aapt2'), 'link', '-I', str(sdk / 'platforms/android-36/android.jar'),
                            '--manifest', str(manifest), '-o', str(compiled), '--min-sdk-version', '26', '--target-sdk-version', '36'], check=True)
            with zipfile.ZipFile(compiled) as bundle:
                apk = candidate(label, {'AndroidManifest.xml': bundle.read('AndroidManifest.xml')})
            rejects(label, lambda: guard.check_pair(apk, test), expected)
        apk = candidate('fixture', {'assets/reviews.bin': b'public test fixture'})
        rejects('fixture', lambda: guard.check_pair(apk, test), 'Unapproved asset/fixture')
        name = 'lib/arm64-v8a/liboms_ffi.so'
        apk = candidate('test-seed', {name: originals[name] + b'abandon ' * 11 + b'about'})
        rejects('test-seed', lambda: guard.check_pair(apk, test), 'Forbidden test marker')
        rejects('wrong-test-apk', lambda: guard.check_pair(preview, official), 'Unexpected comparison test application ID')
        with zipfile.ZipFile(test) as bundle:
            test_entries = {name: bundle.read(name) for name in bundle.namelist()}
        for label, target, runner in (
            ('wrong-target', 'org.oms.signer', 'org.oms.signer.BindingInstrumentation'),
            ('wrong-runner', 'org.oms.signer.preview', 'org.oms.signer.HostInstrumentation'),
        ):
            manifest = work / 'AndroidManifest.xml'
            manifest.write_text('<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="org.oms.signer.preview.test">'
                '<instrumentation android:name="' + runner + '" android:targetPackage="' + target + '"/><application/></manifest>')
            compiled = work / (label + '-manifest.apk')
            subprocess.run([str(sdk / 'build-tools/35.0.0/aapt2'), 'link', '-I', str(sdk / 'platforms/android-36/android.jar'),
                            '--manifest', str(manifest), '-o', str(compiled), '--min-sdk-version', '26', '--target-sdk-version', '36'], check=True)
            entries = dict(test_entries)
            with zipfile.ZipFile(compiled) as bundle:
                entries['AndroidManifest.xml'] = bundle.read('AndroidManifest.xml')
            patched = work / (label + '.apk')
            with zipfile.ZipFile(patched, 'w') as bundle:
                for name, value in entries.items():
                    bundle.writestr(name, value)
            rejects(label, lambda: guard.check_pair(preview, patched), 'Comparison instrumentation target or runner differs')
    print('PASS: comparison APK isolation and shared package protections')


if __name__ == '__main__':
    main()
