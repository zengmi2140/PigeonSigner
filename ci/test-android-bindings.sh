#!/bin/sh
# Run against exactly one USB device; test code lives in the separate test APK.
set -eu
cd "$(dirname "$0")/.."
gradle="${OMS_GRADLE:-$HOME/.local/share/oms-dev/gradle-8.13/bin/gradle}"
[ -x "$gradle" ] || { printf 'FAIL: Gradle not found at %s; set OMS_GRADLE (see docs/development/快速开始.md)\n' "$gradle" >&2; exit 1; }
for variant in debug release; do
    if [ "$variant" = release ]; then
        "$gradle" -p app-android -Poms.releaseTest=true assembleRelease assembleReleaseAndroidTest --console=plain
    else
        "$gradle" -p app-android assembleDebug assembleDebugAndroidTest --console=plain
    fi
    adb -d install -r "app-android/build/outputs/apk/$variant/OpenMobileSigner-$variant.apk"
    adb -d install -r "app-android/build/outputs/apk/androidTest/$variant/OpenMobileSigner-$variant-androidTest.apk"
    result=$(adb -d shell am instrument -w org.oms.signer.test/org.oms.signer.BindingInstrumentation)
    printf '%s\n' "$result"
    printf '%s\n' "$result" | rg -q 'INSTRUMENTATION_RESULT: result=PASS: native binding version 0.1.0'
    printf '%s\n' "$result" | rg -q 'INSTRUMENTATION_CODE: -1'
done
