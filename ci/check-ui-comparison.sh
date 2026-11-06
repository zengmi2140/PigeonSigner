#!/bin/sh
# A-134 fixed comparison identity; no device install and no release bypass.
set -eu
cd "$(dirname "$0")/.."
gradle="${OMS_GRADLE:-$HOME/.local/share/oms-dev/gradle-8.13/bin/gradle}"
"$gradle" -p app-android --offline --console=plain -Poms.uiComparison=true \
    assembleUiComparison assembleUiComparisonAndroidTest lintUiComparison runtimeInventory
apk=app-android/build/outputs/apk/uiComparison/PigeonSigner-uiComparison.apk
test_apk=app-android/build/outputs/apk/androidTest/uiComparison/PigeonSigner-uiComparison-androidTest.apk
python3 ci/check-ui-comparison.py "$apk" "$test_apk" --out app-android/build/reports/ui-comparison-package.json
python3 ci/test-ui-comparison.py app-android/build/outputs/apk/release/PigeonSigner-release-unsigned.apk "$apk" "$test_apk"
mkdir -p app-android/build/reports/ui-comparison
negative=app-android/build/reports/ui-comparison/release-rejected.log
if "$gradle" -p app-android --offline --console=plain -Poms.uiComparison=true assembleRelease --dry-run > "$negative" 2>&1; then
    printf 'FAIL: comparison accepted Release tasks\n' >&2
    exit 1
fi
grep -q 'UI comparison cannot run Release tasks' "$negative"
negative=app-android/build/reports/ui-comparison/signing-rejected.log
if "$gradle" -p app-android --offline --console=plain -Poms.uiComparison=true -Poms.releaseTest=true help > "$negative" 2>&1; then
    printf 'FAIL: comparison accepted releaseTest\n' >&2
    exit 1
fi
grep -q 'UI comparison is Debug-only and cannot use releaseTest' "$negative"
printf 'UI comparison build, APK/target negatives and Release rejection passed.\n'
negative=app-android/build/reports/ui-comparison/debug-rejected.log
if "$gradle" -p app-android --offline --console=plain -Poms.uiComparison=true assembleDebug --dry-run > "$negative" 2>&1; then
    printf 'FAIL: comparison accepted regular Debug tasks\n' >&2
    exit 1
fi
grep -q 'UI comparison cannot run regular Debug tasks' "$negative"
printf 'UI comparison also rejects regular Debug task mixing.\n'
