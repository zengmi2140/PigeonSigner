<!-- source-sha256: 5a0bb95b291ee92bb1773014d9b973547e134c4885f7b736537a7ed6797efc5a -->

# Pinned environments and reproducible builds

> **Audience**: Developers and reviewers building, signing, or verifying Android APKs with a pinned toolchain.

The project provides macOS, Linux, and Docker build entry points. Builds produce Android APKs only and require no phone, reader, or physical card. Production phones must still meet the [offline deployment requirements](../02-threat-model.md#3-device-storage-and-recovery).

Tool versions are governed by [ci/toolchain.json](../../../ci/toolchain.json) and [rust-toolchain.toml](../../../rust-toolchain.toml). The container also pins digests for the Ubuntu base image, Temurin JDK, Gradle distribution, Android command-line tools, and Linux x86_64 rustup-init installer. The installer version and digest come from the [official Rust archive](https://static.rust-lang.org/rustup/archive/1.29.4/x86_64-unknown-linux-gnu/rustup-init.sha256); verify SHA-256 before execution. The repository does not pin individual digests for the NDK and Build Tools installed by SDK Manager or apt packages. Check the container declarations against the manifest before building, then check actual tool versions inside the container. When updating tool versions, update the manifest, container parameters, and build checks together.

Gradle version locks constrain dependency versions; the [verification manifest](../../../app-android/gradle/verification-metadata.xml) also constrains SHA-256 digests of build plugins, dependency files, and metadata. Routine builds use strict verification by default. During upgrades, collect the files actually needed for builds, tests, and lint with `--write-verification-metadata sha256` in separate macOS and Linux container copies. Check upstream sources and independently downloaded digests before merging platform differences; investigate any digest conflict for the same file first. Do not automatically rewrite the manifest in CI or disable verification to pass checks.

## 1. Pinned Docker environment

Docker Engine or Docker Desktop is required. The container always uses `linux/amd64`; Docker Desktop provides compatibility on Apple Silicon. The source directory is mounted writable in the container, leaving APKs and build reports on the host. Gradle, Cargo, and Android user caches use Docker volumes and are not written into the source directory.

From the repository root:

```bash
scripts/build-android-container.sh build
scripts/build-android-container.sh release
```

After the Release build, inspect:

```text
app-android/build/outputs/apk/release/PigeonSigner-release-unsigned.apk
app-android/build/reports/package.json
app-android/build/reports/runtime-coordinates.json
```

Debug build:

```bash
scripts/build-android-container.sh debug
```

Run the reproducible-build check in the same pinned environment (output defaults to `build/reports/reproducible`; a custom output directory may also be supplied):

```bash
scripts/build-android-container.sh reproducible [output-directory]
```

Enter the container to troubleshoot the environment:

```bash
scripts/build-android-container.sh shell
```

The default image name is `pigeon-signer-android-build:local`. Use `OMS_ANDROID_IMAGE` to specify another image name and `OMS_ANDROID_CACHE_PREFIX` to isolate cache groups.

The container build script runs `cargo fetch --locked`, UniFFI binding checks, the Gradle Release build, lint, runtime dependency inventory, and `ci/check-package.py`. It does not produce a package signed with a production certificate.

## 2. macOS builds

See [Quick start](quick-start.md) for host preparation and the first build. Before verifying a build, run `python3 ci/check-android-toolchain.py` to verify actual tool versions and use `sh ci/check-android.sh` to check the Android build.

## 3. Linux builds

Configure SDK, NDK, and tool paths on the Linux host according to [Quick start](quick-start.md). Use [section 1](#1-pinned-docker-environment) when the same isolated environment as CI is needed.

The build script automatically selects the Linux-generated `target/debug/liboms_ffi.so`. Gradle, Python, and UniFFI bindgen can be found on `PATH` or specified with `OMS_GRADLE`, `OMS_PYTHON`, and `OMS_BINDGEN`, respectively.

## 4. Personal builds and signing

For independent verification, first retain the original unsigned Release. The following example creates a personal installation package only. The project's [artifact classifications and production signing process](testing/release-testing.md) are maintained in the release acceptance document.

When signing an unsigned Release yourself, use a personally held keystore. Do not put the keystore, passwords, or signing parameters in the repository, logs, backups, or chat records.

```bash
APK=app-android/build/outputs/apk/release/PigeonSigner-release-unsigned.apk
SIGNED=build/PigeonSigner-release-signed.apk
mkdir -p build

"$ANDROID_HOME/build-tools/35.0.0/apksigner" sign \
  --ks "$HOME/.android/pigeon-signer-release.jks" \
  --ks-key-alias pigeon-signer \
  --out "$SIGNED" "$APK"

"$ANDROID_HOME/build-tools/35.0.0/apksigner" verify --verbose --print-certs "$SIGNED"
```

## 5. SHA-256 verification

On macOS:

```bash
shasum -a 256 app-android/build/outputs/apk/release/PigeonSigner-release-unsigned.apk
```

On Linux:

```bash
sha256sum app-android/build/outputs/apk/release/PigeonSigner-release-unsigned.apk
```

Python also provides a cross-platform result:

```bash
python3 - "app-android/build/outputs/apk/release/PigeonSigner-release-unsigned.apk" <<'PY'
import hashlib
import sys
from pathlib import Path

path = Path(sys.argv[1])
print(hashlib.sha256(path.read_bytes()).hexdigest(), path)
PY
```

When recording SHA-256, also record the source commit, build entry point, toolchain manifest version, and signing certificate fingerprint. An unsigned package has no certificate fingerprint.

## 6. Reproducible builds and official APK verification

The project's reproducible-build script rebuilds the unsigned APK in two clean source directories and compares APK bytes, ZIP entries, native libraries, and bindings.

In the pinned Docker environment, first complete the `release` build, then run:

```bash
scripts/build-android-container.sh release
scripts/build-android-container.sh reproducible build/reports/reproducible
cat build/reports/reproducible/comparison.json
```

When building directly on the host, first generate a normal unsigned candidate package, then run:

```bash
mkdir -p build/reports
gradle -p app-android --console=plain clean assembleRelease lint runtimeInventory
python3 ci/check-package.py \
  app-android/build/outputs/apk/release/PigeonSigner-release-unsigned.apk
python3 ci/check-reproducible.py --out build/reports/reproducible
cat build/reports/reproducible/comparison.json
```

`equal` in the result must be `true`. The container build is the recommended entry point for a pinned environment and is suitable for producing unsigned candidates and independently verifying build results.

When comparing an official APK, use the same source commit, build variant, and ABI scope. Signed APKs contain certificates and signature blocks; project scripts compare unsigned Release APKs by default. Re-signing by a distribution channel changes the file digest, so check the unsigned artifact and distribution certificate separately.

Passing build checks proves only that the artifact is consistent with the source and toolchain. It does not replace physical-card, camera, and QR interoperability acceptance, nor does it imply an independent security audit or satisfaction of the [prerequisites for real-asset use](../02-threat-model.md#before-using-real-assets).
