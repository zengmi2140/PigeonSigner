#!/bin/sh
# Device tests are a separate mandatory acceptance gate, never an implicit skip.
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
[ -x "$gradle" ] || { printf 'FAIL: Gradle not found at %s; set OMS_GRADLE (see docs/development/快速开始.md)\n' "$gradle" >&2; exit 1; }
python3 ci/check-android-toolchain.py
python3 ci/check-localization.py
sh scripts/build-android.sh --check-bindings
# Release evidence must not inherit stale incremental Kotlin/R8 outputs.
"$gradle" -p app-android --offline --console=plain clean
"$gradle" -p app-android --offline --console=plain \
    languageChecks sessionChecks inputChecks qrChecks cameraChecks accountChecks reviewChecks signingChecks lifecycleChecks cardChannelChecks nfcChecks pinChecks cardCopyChecks cardIdentityChecks keycardRegistryChecks walletProfileRegistryChecks cardErrorChecks cardInitChecks cardResetChecks keycardManageChecks cardPinManageChecks \
    assembleDebug assembleRelease lint runtimeInventory
python3 ci/check-package.py app-android/build/outputs/apk/release/PigeonSigner-release-unsigned.apk \
    --out app-android/build/reports/package.json
python3 ci/check-package.py app-android/build/outputs/apk/debug/PigeonSigner-debug.apk --locales-only
python3 ci/test-package-guards.py app-android/build/outputs/apk/release/PigeonSigner-release-unsigned.apk
printf '\nAndroid build/package checks passed. Device and optical acceptance remain separate.\n'
