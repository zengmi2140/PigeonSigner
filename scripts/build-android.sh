#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
bindgen="${OMS_BINDGEN:-$HOME/.local/share/oms-dev/uniffi-0.31.2/bin/uniffi-bindgen}"
gradle="${OMS_GRADLE:-$HOME/.local/share/oms-dev/gradle-8.13/bin/gradle}"
case "${1:-}" in
    ""|--native-only) ;;
    *) printf 'Usage: %s [--native-only]\n' "$0" >&2; exit 2 ;;
esac
cargo build --locked -p oms-ffi
"$bindgen" generate target/debug/liboms_ffi.dylib --language kotlin \
    --config crates/oms-ffi/uniffi.toml --out-dir app-android/src/main/generated --no-format
/usr/bin/python3 - <<'PY'
from pathlib import Path
for path in Path('app-android/src/main/generated').rglob('*.kt'):
    path.write_text('\n'.join(line.rstrip() for line in path.read_text().splitlines()) + '\n')
PY
cargo ndk -t arm64-v8a -t x86_64 -o app-android/src/main/jniLibs build --release --locked -p oms-ffi
if [ "${1:-}" != --native-only ]; then
    "$gradle" -p app-android assembleDebug assembleRelease lint --console=plain
fi
