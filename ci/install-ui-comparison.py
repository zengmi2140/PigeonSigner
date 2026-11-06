#!/usr/bin/env python3
"""Install A-134's fixed comparison pair, proving the existing product is untouched."""
import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import subprocess

ROOT = Path(__file__).resolve().parent.parent
spec = importlib.util.spec_from_file_location('ui_pair_guard', ROOT / 'ci/check-ui-comparison.py')
guard = importlib.util.module_from_spec(spec)
spec.loader.exec_module(guard)
OLD_ID = 'org.oms.signer'
require = guard.release_guard.require


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apk', required=True, type=Path)
    parser.add_argument('--test-apk', required=True, type=Path)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--out', required=True, type=Path)
    args = parser.parse_args()
    pair = guard.check_pair(args.apk.resolve(), args.test_apk.resolve())
    sdk = Path(os.environ['ANDROID_HOME'])
    keytool = str(Path(os.environ['JAVA_HOME']) / 'bin/keytool')
    certificate = subprocess.check_output([keytool, '-exportcert', '-alias', 'androiddebugkey',
        '-keystore', str(Path.home() / '.android/debug.keystore'), '-storepass', 'android'])
    certificate_sha256 = hashlib.sha256(certificate).hexdigest()
    for apk in (args.apk, args.test_apk):
        signature = subprocess.check_output([str(sdk / 'build-tools/35.0.0/apksigner'), 'verify', '--print-certs', str(apk)], text=True)
        signers = re.findall(r'Signer #\d+ certificate SHA-256 digest: ([a-fA-F0-9]{64})', signature)
        require(len(signers) == 1 and signers[0].lower() == certificate_sha256, 'Comparison must use the current authorized Debug certificate')
    adb = str(sdk / 'platform-tools/adb')
    devices = subprocess.check_output([adb, 'devices', '-l'], text=True).splitlines()
    require(any(line.split()[:2] == [args.serial, 'device'] and 'usb:' in line for line in devices), 'Expected one explicitly selected authorized USB device')

    def call(*command, check=True):
        return subprocess.run([adb, '-s', args.serial, *command], check=check, text=True,
                              capture_output=True, timeout=120)

    def snapshot():
        paths = [line.removeprefix('package:') for line in call('shell', 'pm', 'path', OLD_ID).stdout.splitlines() if line.startswith('package:')]
        require(paths, 'Existing product must be present before and after comparison install')
        digests = call('shell', 'sha256sum', *paths).stdout.splitlines()
        apk_hashes = {line.split(None, 1)[1].strip(): line.split(None, 1)[0] for line in digests}
        require(set(apk_hashes) == set(paths) and all(re.fullmatch('[a-f0-9]{64}', value) for value in apk_hashes.values()), 'Incomplete old APK hashes')
        info = call('shell', 'dumpsys', 'package', OLD_ID).stdout
        fields = {name: re.search(pattern, info) for name, pattern in (
            ('uid', r'\b(?:userId|appId)=(\d+)'), ('version_code', r'\bversionCode=(\d+)'), ('version_name', r'\bversionName=([^\n]+)'),
            ('last_update', r'\blastUpdateTime=([^\n]+)'),
        )}
        require(all(fields.values()), 'Incomplete old package identity')
        return {'apks': apk_hashes, **{name: value[1].strip() for name, value in fields.items()}}

    before = snapshot()
    packages = call('shell', 'pm', 'list', 'packages').stdout.splitlines()
    prior = json.loads(args.out.read_text()) if args.out.is_file() else {}
    for package, field in ((guard.APPLICATION_ID, 'product'), (guard.TEST_ID, 'test')):
        if 'package:' + package not in packages:
            continue
        require(prior.get('installed') is True and prior.get('serial') == args.serial and prior.get('after') == before,
                'Existing comparison package needs a matching prior install receipt; stop without uninstall')
        paths = [line.removeprefix('package:') for line in call('shell', 'pm', 'path', package).stdout.splitlines() if line.startswith('package:')]
        require(len(paths) == 1, 'Unexpected split/unknown comparison package')
        actual_hash = call('shell', 'sha256sum', paths[0]).stdout.split()[0]
        expected_hash = prior['checked_pair']['apk_sha256'] if field == 'product' else prior['test_apk_sha256']
        require(actual_hash == expected_hash, 'Existing comparison differs from the known receipt; stop without clearing data')
    args.out.parent.mkdir(parents=True, exist_ok=True)
    evidence = {'serial': args.serial, 'before': before, 'checked_pair': pair,
                'test_apk_sha256': hashlib.sha256(args.test_apk.read_bytes()).hexdigest(),
                'signer_certificate_sha256': certificate_sha256, 'installed': False}
    args.out.write_text(json.dumps(evidence, ensure_ascii=False, indent=2) + '\n')
    try:
        require(hashlib.sha256(args.apk.read_bytes()).hexdigest() == pair['apk_sha256'], 'APK changed after validation')
        for apk, expected_hash in ((args.apk, pair['apk_sha256']), (args.test_apk, evidence['test_apk_sha256'])):
            require(hashlib.sha256(apk.read_bytes()).hexdigest() == expected_hash, 'Install artifact changed after validation')
            installed = call('install', '-r', '-g', str(apk.resolve()), check=False)
            require(installed.returncode == 0 and 'Success' in installed.stdout, installed.stdout + installed.stderr)
        after = snapshot()
        evidence['after'] = after
        require(before == after, 'Existing product identity/path/hash changed; stop, never uninstall automatically')
        evidence['installed'] = True
        evidence['old_product_unchanged'] = True
        print('PASS: comparison pair installed; original APK paths, hashes, UID, version and update time unchanged')
    finally:
        args.out.write_text(json.dumps(evidence, ensure_ascii=False, indent=2) + '\n')


if __name__ == '__main__':
    main()
