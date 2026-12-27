#!/bin/sh
# Run against exactly one USB device; test code lives in the separate test APK.
set -eu
cd "$(dirname "$0")/.."
toolchain_value() {
    python3 - "$1" <<'PY'
import json
import sys
with open("ci/toolchain.json", encoding="utf-8") as stream:
    print(json.load(stream)[sys.argv[1]])
PY
}
gradle_version="$(toolchain_value gradle)"
gradle="${OMS_GRADLE:-$(command -v gradle 2>/dev/null || true)}"
[ -n "$gradle" ] || gradle="$HOME/.local/share/oms-dev/gradle-${gradle_version}/bin/gradle"
application_id="$(cat ci/android-package-id.txt)"
test_application_id="${application_id}.test"
component="${test_application_id}/org.oms.signer.BindingInstrumentation"
[ -x "$gradle" ] || { printf 'FAIL: Gradle not found at %s; set OMS_GRADLE (see docs/en/development/quick-start.md)\n' "$gradle" >&2; exit 1; }
for variant in debug release; do
    if [ "$variant" = release ]; then
        "$gradle" -p app-android -Poms.releaseTest=true assembleRelease assembleReleaseAndroidTest --console=plain
    else
        "$gradle" -p app-android assembleDebug assembleDebugAndroidTest --console=plain
    fi
    adb -d install -r "app-android/build/outputs/apk/$variant/PigeonSigner-$variant.apk"
    adb -d install -r "app-android/build/outputs/apk/androidTest/$variant/PigeonSigner-$variant-androidTest.apk"
    result=$(adb -d shell am instrument -w "$component")
    printf '%s\n' "$result"
    printf '%s\n' "$result" | rg -q 'INSTRUMENTATION_RESULT: result=PASS: native binding version 0.1.0'
    printf '%s\n' "$result" | rg -q 'INSTRUMENTATION_CODE: -1'
done
