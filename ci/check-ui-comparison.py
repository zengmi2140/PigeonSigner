#!/usr/bin/env python3
"""Validate only A-134's Debug UI comparison APK and its independent test target."""
import argparse
import importlib.util
import json
import os
from pathlib import Path
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / 'ci'))
from android_device_config import instrumentation_info, package_id_from_apk

spec = importlib.util.spec_from_file_location('release_package_guard', ROOT / 'ci/check-package.py')
release_guard = importlib.util.module_from_spec(spec)
spec.loader.exec_module(release_guard)
APPLICATION_ID = 'org.oms.signer.preview'
TEST_ID = APPLICATION_ID + '.test'
LABEL = 'Pigeon Signer · UI 对照'
RUNNER = 'org.oms.signer.BindingInstrumentation'


def check_pair(apk, test_apk):
    release_guard.require(package_id_from_apk(apk) == APPLICATION_ID, 'Unexpected comparison application ID')
    result = release_guard.check_comparison(apk)
    aapt = Path(os.environ['ANDROID_HOME']) / 'build-tools/35.0.0/aapt'
    badging = subprocess.check_output([str(aapt), 'dump', 'badging', str(apk)], text=True)
    label = re.search(r"(?m)^application-label:'([^']+)'", badging)
    release_guard.require(label is not None and label[1] == LABEL, 'Missing explicit UI comparison label')
    release_guard.require(package_id_from_apk(test_apk) == TEST_ID, 'Unexpected comparison test application ID')
    runner, target = instrumentation_info(test_apk)
    release_guard.require((runner, target) == (RUNNER, APPLICATION_ID), 'Comparison instrumentation target or runner differs')
    result.update(application_id=APPLICATION_ID, test_application_id=TEST_ID, label=LABEL,
                  runner=runner, target=target, temporary_ui_comparison=True)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('apk', type=Path)
    parser.add_argument('test_apk', type=Path)
    parser.add_argument('--out', type=Path)
    args = parser.parse_args()
    result = check_pair(args.apk.resolve(), args.test_apk.resolve())
    if args.out:
        args.out.parent.mkdir(parents=True, exist_ok=True)
        args.out.write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n')
    print('UI comparison package checks passed:', result['apk_sha256'])


if __name__ == '__main__':
    main()
