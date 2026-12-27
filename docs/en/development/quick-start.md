<!-- source-sha256: 6869dc0818940298a487af70a8d428172424483f31672b992751ed2719a51571 -->

# Development quick start

> **Audience**: Contributors and agents setting up a development environment and building the Android app from source for the first time.

Follow these steps on macOS or Linux to build a debug APK and an unsigned release APK. The Android build generates UniFFI bindings on the host; desktop card readers require the PC/SC framework. Windows builds have not yet been validated. For details on the platforms tested, see [Test results and coverage](testing/evidence.md#compatibility-and-validation-scope).

If you need specific tool versions, start with [Pinned environments and reproducible builds](reproducible-builds.md). This guide explains how to build directly on a macOS or Linux host.

You can build the app without a phone, a reader, or a physical card. You can download dependencies on the development computer. The signing phone must still meet the [offline deployment requirements](../02-threat-model.md#3-device-storage-and-recovery).

## 1. Get the source and prepare the tools

Install Git, rustup, Python 3, and ripgrep. macOS also requires Xcode Command Line Tools. Confirm that `clang --version` and `python3 --version` work. Build scripts and Gradle tasks look for Python on `PATH`; a build machine can also specify its path with `OMS_PYTHON`.

```bash
git clone https://github.com/zengmi2140/PigeonSigner.git
cd PigeonSigner
rustup show
cat ci/toolchain.json
```

If you already have a checkout, run the last two commands from the repository root. Run all subsequent commands from the root in the same terminal. Prepare the tools according to the [Rust toolchain](../../../rust-toolchain.toml) and [pinned version manifest](../../../ci/toolchain.json), obtaining them from official sources and checking their versions and digests.

| Tool | Preparation |
| --- | --- |
| Rust | rustup selects the toolchain according to the repository configuration. Confirm that `rustfmt`, `clippy`, and both the `aarch64-linux-android` and `x86_64-linux-android` targets are installed. |
| JDK, Gradle | Install the exact JDK version in the manifest. Obtain the corresponding Gradle version from the [Gradle distribution directory](https://services.gradle.org/distributions/) and extract it. The project does not currently commit a Gradle Wrapper. Build scripts can find Gradle on `PATH`, or you can specify its path with `OMS_GRADLE`. |
| Android SDK, NDK | Use Android Studio SDK Manager to install SDK Platform (`compile_sdk`), Build Tools (`build_tools`), Platform Tools, and the specified NDK version (`ndk`). |

## 2. Configure paths and install development tools

The following example uses the default SDK directory and a personal tools directory. Adjust the paths to match your installation and keep them local. Update the example version numbers when the manifest changes.

```bash
export OMS_DEV_TOOLS="$HOME/.local/share/oms-dev"
export JAVA_HOME="$(/usr/libexec/java_home -v 17)"  # macOS; on Linux, use the local JDK 17 path
export ANDROID_HOME="$HOME/Library/Android/sdk"  # Linux commonly uses "$HOME/Android/Sdk"; check your installation
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/30.0.16248370"
export OMS_GRADLE="$OMS_DEV_TOOLS/gradle-8.13/bin/gradle"
export OMS_BINDGEN="$OMS_DEV_TOOLS/uniffi-0.31.2/bin/uniffi-bindgen"
export PATH="$JAVA_HOME/bin:$HOME/.cargo/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/build-tools/35.0.0:$PATH"
```

`java_home -v 17` selects by major version only. If multiple JDKs are installed, confirm that `java -version` exactly matches `java` in the manifest. If necessary, set `JAVA_HOME` explicitly and update `PATH`.

Install any missing Cargo tools, then run the [toolchain check](../../../ci/check-android-toolchain.py). The UniFFI command-line tool is installed separately; product dependencies do not need the CLI feature enabled.

```bash
cargo install cargo-ndk --version 4.1.2 --locked
cargo install cargo-deny --version 0.20.2 --locked
cargo install uniffi --version 0.31.2 --features cli --locked \
  --bin uniffi-bindgen --root "$OMS_DEV_TOOLS/uniffi-0.31.2"
python3 ci/check-android-toolchain.py
```

Continue once you see `Pinned Android toolchain passed`. Keep the repository's default `target/` and `~/.gradle/caches/` locations: binding generation and license material collection read files from them.

## 3. First build

Open `app-android` in Android Studio. In Gradle settings, select Local installation and point it to the Gradle 8.13 installation directory; select JDK 17 for Gradle JDK. The official complete distribution with `src` is recommended to avoid resolving Gradle sources separately during sync. If sync reports a verification error, first check the tool versions and the report; do not disable dependency verification.

Download the locked dependencies and build while online. The Android Gradle plugin and Kotlin versions are specified in the [version catalog](../../../app-android/gradle/libs.versions.toml) and are obtained automatically by Gradle.

```bash
cargo fetch --locked
sh scripts/build-android.sh
```

The [build script](../../../scripts/build-android.sh) compiles the host Rust library, regenerates Kotlin bindings, builds native libraries for arm64-v8a and x86_64, then runs Debug and Release builds and lint. After a successful build, find the artifacts under `app-android/build/outputs/apk/`.

| Relative path | Purpose |
| --- | --- |
| `debug/PigeonSigner-debug.apk` | Installable debug package |
| `release/PigeonSigner-release-unsigned.apk` | Unsigned candidate package; cannot be installed directly |

Before running offline Gradle checks for the first time, run the following command once while online. JVM checks share the test runtime; `sessionChecks` can fetch those dependencies, while `runtimeInventory` generates the Release runtime dependency inventory.

```bash
"$OMS_GRADLE" -p app-android --console=plain sessionChecks runtimeInventory
```

## 4. Continue development

- See [Code navigation](code-navigation.md) to locate implementations. Select checks for contributions and delivery according to the [contribution guide](../../../CONTRIBUTING.md) and [Testing and acceptance](testing.md).
- Full automated checks also require OpenSSL and the Bitcoin Core version specified by `judges.bitcoin_core` in the manifest. Add its `bin` directory to `PATH` and check the versions with `bitcoind -nosettings -version` and `bitcoin-cli -version`. Regtest uses an isolated temporary node and does not require chain synchronization.
- Before device tests, prepare the test APK cache as described in [Android device testing](testing/android-device-testing.md#1-device-preparation-and-full-regression). When regenerating vectors or running specialized verification tools, prepare the pinned sources and independent tools according to the [vector instructions](../../../test-vectors/README.md).

## 5. Common environment problems

| Symptom | Troubleshooting |
| --- | --- |
| Gradle or bindgen not found | Use `ls -l "$OMS_GRADLE" "$OMS_BINDGEN"` to confirm that the variables point to executables. Set both variables when using a custom tools root as well. |
| `Toolchain drift` or missing SDK files | Compare the actual values in the error with the manifest. Check that `JAVA_HOME` and `PATH` agree, that the platforms and Build Tools under `ANDROID_HOME` are complete, and that `ANDROID_NDK_HOME` points to a version directory containing `source.properties`. |
| Gradle cannot find dependencies offline | Return to [First build](#3-first-build) and rerun the tasks for the missing dependencies while online. Keep the lockfiles; do not use `--write-locks` or upgrade dependencies to bypass the failure. |
| Native library or JNA fails to load | Check the Rust targets and default output directories, then rerun the build script and JVM cache command. For binding differences, first check the [generation entry point](code-navigation.md#4-desktop-tools-builds-and-routine-scripts), then check against [targeted feedback](testing.md#2-targeted-feedback). |
| cargo-deny cannot acquire a cache lock or update the vulnerability database | Check concurrent processes, cache directory permissions, and network access on the development machine. Gradle offline mode does not cover Cargo or vulnerability database updates. |
