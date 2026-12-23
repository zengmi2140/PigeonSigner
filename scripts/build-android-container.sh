#!/bin/sh
set -eu

root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
image="${OMS_ANDROID_IMAGE:-pigeon-signer-android-build:local}"
cache_prefix="${OMS_ANDROID_CACHE_PREFIX:-pigeon-signer-android}"

require_docker() {
    command -v docker >/dev/null 2>&1 || {
        printf 'FAIL: Docker is required for the container build\n' >&2
        exit 1
    }
}

prepare_volume() {
    volume=$1
    docker volume create "$volume" >/dev/null
    docker run --platform linux/amd64 --rm -u 0 -v "$volume:/cache" "$image" \
        sh -c "mkdir -p /cache && chown -R $(id -u):$(id -g) /cache"
}

run_in_container() {
    tty_flag=$1
    shift
    gradle_cache="${cache_prefix}-gradle"
    cargo_cache="${cache_prefix}-cargo"
    android_cache="${cache_prefix}-android"
    prepare_volume "$gradle_cache"
    prepare_volume "$cargo_cache"
    prepare_volume "$android_cache"
    docker run --platform linux/amd64 --rm "$tty_flag" \
        --user "$(id -u):$(id -g)" \
        -e HOME=/home/container \
        -e CARGO_HOME=/home/container/.cargo \
        -e GRADLE_USER_HOME=/home/container/.gradle \
        -e GRADLE_OPTS=-Duser.home=/home/container \
        -e ANDROID_USER_HOME=/home/container/.android \
        -v "$root:/workspace" \
        -v "$gradle_cache:/home/container/.gradle" \
        -v "$cargo_cache:/home/container/.cargo" \
        -v "$android_cache:/home/container/.android" \
        -w /workspace \
        "$image" "$@"
}

run_build() {
    mode=$1
    if [ "$mode" != debug ]; then
        command='python3 ci/check-android-toolchain.py --container
cargo fetch --locked
sh scripts/build-android.sh --check-bindings
gradle -p app-android --console=plain clean assembleRelease lint runtimeInventory
python3 ci/check-package.py app-android/build/outputs/apk/release/PigeonSigner-release-unsigned.apk --out app-android/build/reports/package.json'
        if [ "$mode" = ci ]; then
            command="$command"'
gradle -p app-android --console=plain jvmChecks
python3 ci/test-package-guards.py app-android/build/outputs/apk/release/PigeonSigner-release-unsigned.apk'
        fi
    else
        command='python3 ci/check-android-toolchain.py --container
cargo fetch --locked
sh scripts/build-android.sh --check-bindings
gradle -p app-android --console=plain assembleDebug lint'
    fi
    run_in_container -i sh -ec "$command"
}

require_docker
case "${1:-}" in
    build)
        python3 "$root/ci/check-android-toolchain.py" --config-only
        docker build --platform linux/amd64 --file "$root/Dockerfile.android" --tag "$image" "$root"
        ;;
    debug|release|ci)
        run_build "$1"
        ;;
    reproducible)
        out_dir="${2:-build/reports/reproducible}"
        run_in_container -i python3 ci/check-reproducible.py --out "$out_dir"
        ;;
    shell)
        run_in_container -it bash
        ;;
    *)
        printf 'Usage: %s build|debug|release|ci|reproducible [out_dir]|shell\n' "$0" >&2
        exit 2
        ;;
esac
