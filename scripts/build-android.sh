#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
toolchain_value() {
    /usr/bin/python3 - "$1" <<'PY'
import json
import sys
with open("ci/toolchain.json", encoding="utf-8") as stream:
    print(json.load(stream)[sys.argv[1]])
PY
}
bindgen_version="$(toolchain_value uniffi_bindgen)"
gradle_version="$(toolchain_value gradle)"
ndk_version="$(toolchain_value ndk)"
bindgen="${OMS_BINDGEN:-$HOME/.local/share/oms-dev/uniffi-${bindgen_version}/bin/uniffi-bindgen}"
gradle="${OMS_GRADLE:-$HOME/.local/share/oms-dev/gradle-${gradle_version}/bin/gradle}"
case "${1:-}" in
    ""|--native-only|--check-bindings) ;;
    *) printf 'Usage: %s [--native-only|--check-bindings]\n' "$0" >&2; exit 2 ;;
esac
[ -x "$bindgen" ] || { printf 'FAIL: uniffi-bindgen not found at %s; set OMS_BINDGEN (see docs/development/快速开始.md)\n' "$bindgen" >&2; exit 1; }
cargo build --locked -p oms-ffi
binding_out=app-android/src/main/generated
if [ "${1:-}" = --check-bindings ]; then
    binding_out=$(mktemp -d "${TMPDIR:-/tmp}/oms-bindings.XXXXXX")
    trap 'rm -rf "$binding_out"' EXIT HUP INT TERM
fi
"$bindgen" generate target/debug/liboms_ffi.dylib --language kotlin \
    --config crates/oms-ffi/uniffi.toml --out-dir "$binding_out" --no-format
/usr/bin/python3 - "$binding_out" <<'PY'
from pathlib import Path
import sys
for path in Path(sys.argv[1]).rglob('*.kt'):
    path.write_text('\n'.join(line.rstrip() for line in path.read_text().splitlines()) + '\n')
PY
if [ "${1:-}" = --check-bindings ]; then
    diff -ru app-android/src/main/generated "$binding_out"
    exit 0
fi
test "$(sed -n 's/^Pkg.Revision *= *//p' "$ANDROID_NDK_HOME/source.properties")" = "$ndk_version"
# Panic source locations must not encode the checkout or registry cache path.
# The product build leaves the Keycard BIP86 entry compiled out; only the dedicated
# internal acceptance build enables the feature (docs/04 section 8.6).
features=""
native_out="app-android/src/main/jniLibs"
if [ "${OMS_KEYCARD_BIP86_ACCEPTANCE:-0}" = "1" ]; then
    features="--features keycard-bip86-acceptance"
    native_out="app-android/build/keycard-bip86-acceptance/jniLibs"
fi
# shellcheck disable=SC2086
RUSTFLAGS="${RUSTFLAGS:-} --remap-path-prefix=$PWD=/oms --remap-path-prefix=${CARGO_HOME:-$HOME/.cargo}=/cargo" \
    cargo ndk -t arm64-v8a -t x86_64 -o "$native_out" build --release --locked -p oms-ffi $features
if [ "${1:-}" != --native-only ]; then
    [ -x "$gradle" ] || { printf 'FAIL: Gradle not found at %s; set OMS_GRADLE (see docs/development/快速开始.md)\n' "$gradle" >&2; exit 1; }
    "$gradle" -p app-android assembleDebug assembleRelease lint --console=plain
fi
