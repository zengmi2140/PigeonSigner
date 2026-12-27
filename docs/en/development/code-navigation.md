<!-- source-sha256: 88e1153fd929a0be7c1ebe73dfff94fa0d54ec62e1dfe9db5d15bc1af23a6b60 -->

# Code navigation

> **Audience**: Developers and agents locating source by task, tracing cross-layer calls, or reviewing changes.

Use this map to find module entry points, trace calls across layers, see which files are generated, and locate build and validation scripts. Search the source for specific classes and functions. See [03](../03-architecture.md) for module boundaries and dependencies and [04](../04-interfaces.md) for interfaces and transaction rules. Read [02](../02-threat-model.md) before working on secrets, transaction validation, or backends.

## 1. Android screens and sessions

For UI changes, start with the [UI guidelines](../design/ui-guidelines.md), and compare navigation and back behavior with the [page flow](../design/page-flow.md). The top-level routing entry point is [ui/SignerApp.kt](../../../app-android/src/main/java/org/oms/signer/ui/SignerApp.kt).

| Task | Key entry points and cross-layer chain |
| --- | --- |
| Startup, offline gate, foreground/background, and screenshot protection | [MainActivity.kt](../../../app-android/src/main/java/org/oms/signer/MainActivity.kt), [WindowCaptureProtection.kt](../../../app-android/src/main/java/org/oms/signer/WindowCaptureProtection.kt) |
| Shared components, settings, and localization | [ui/](../../../app-android/src/main/java/org/oms/signer/ui) (`Theme.kt`, `Components.kt`, `SettingsScreen.kt`), [i18n/](../../../app-android/src/main/java/org/oms/signer/i18n) (see the [localization guide](android-localization.md) for resource conventions) |
| Home, saved wallets, and card records | `WalletWorkbench.kt` / `WalletDetail.kt` → `WalletProfileHostCoordinator.kt` → `session/WalletProfileRegistry.kt`, `session/CardIdentityRegistry.kt` |
| Cross-process handoff and session controllers | `SessionHandoff.kt`, `SessionLaunchBridge.kt`, `SessionBackHandler.kt` → [session/](../../../app-android/src/main/java/org/oms/signer/session) (`HostState.kt`, `SessionController.kt`, `SessionRuntime.kt`) |
| Camera scanning, QR encoding/decoding, and playback | [camera/](../../../app-android/src/main/java/org/oms/signer/camera) → [oms-ffi/src/qr.rs](../../../crates/oms-ffi/src/qr.rs) → [oms-core/src/qr/](../../../crates/oms-core/src/qr); see [qr/](../../../app-android/src/main/java/org/oms/signer/qr) for Android QR output and playback |

## 2. Wallets and transactions

**First distinguish display issues from decision issues**: for display issues, inspect `ui/transaction/` and FFI return values; for input ownership, change, fee, or signature decisions, inspect `oms-core` and the [transaction vectors](../../../test-vectors/psbt/README.md).

| Task | Cross-layer call chain |
| --- | --- |
| Profile creation, export, and address verification | Android `session/WalletEnrollment.kt` → FFI `public_wallet.rs` / `session.rs` → core [wallet.rs](../../../crates/oms-core/src/wallet.rs) |
| Multisig policy and script verification | FFI `session.rs` → core `wallet/multisig.rs`, `wallet/crypto_output.rs`, `psbt/review/multisig.rs` |
| Import, review, and rejection reasons | Android `session/SessionTransactions.kt` → FFI `review.rs` → core [flow.rs](../../../crates/oms-core/src/flow.rs), [psbt/](../../../crates/oms-core/src/psbt) (message mapping is in `session/TransactionMessages.kt`) |
| Confirmation, card-tap signing, resumption, and export | Android `session/SessionCardAuth.kt` → FFI `signing.rs` / `backend.rs` → core `flow.rs` (independent signature verification and export); UI in `ui/transaction/` |

## 3. Hardware cards and secret handling

- **Channel layer**: Android [card/](../../../app-android/src/main/java/org/oms/signer/card) (`NfcReaderController.kt`, `IsoDepCardChannel.kt`) → FFI `card.rs` → API [card.rs](../../../crates/oms-signer-api/src/card.rs) / [lib.rs](../../../crates/oms-signer-api/src/lib.rs). The card-family dispatch entry point is [oms-ffi/src/card_family/](../../../crates/oms-ffi/src/card_family).
- **Locate by card family**:

| Operation | FFI entry point (`crates/oms-ffi/src/`) | [Satochip](../protocols/satochip.md) (`crates/oms-signer-satochip/src/`) | [Keycard](../protocols/keycard.md) (`crates/oms-signer-keycard/src/`) |
| --- | --- | --- | --- |
| Identification and probing | `card_family/probe.rs` | `profile.rs` | `identify.rs`, `trust.rs` |
| Authorization, accounts, and signing | `card_family/satochip.rs` / `keycard.rs` | `secure_channel.rs`, `signer.rs` | `secure_channel.rs`, `authorize.rs`, `account.rs`, `signer.rs` |
| Initialization, entropy acquisition, and writing to card | `initialization.rs` / `keycard_wallet.rs` / `keycard_setup.rs` / `keycard_credentials.rs` | `initialization/` | `setup.rs`, `authorize.rs`, `wallet.rs`, `credentials.rs` |
| PIN change / PUK unlock | `card_credentials.rs` | `pin_change.rs` | `credentials.rs` |
| Factory reset and verification | `factory_reset.rs` / `keycard_manage.rs` | `factory_reset.rs` | `reset.rs` |

- **Mnemonic and secret buffers**: Android `session/CardInitSeedInput.kt` → FFI `generation.rs` → [oms-card-provisioning/src/](../../../crates/oms-card-provisioning/src) (`import.rs`, `entropy.rs`, `generation.rs`, `worker.rs`). Secret types are centralized in each crate's `secret.rs`.

## 4. Desktop tools, builds, and routine scripts

| Task | Entry points and notes |
| --- | --- |
| Pinned builds and reproduction | [Dockerfile.android](../../../Dockerfile.android), [toolchain manifest](../../../ci/toolchain.json), [Gradle verification metadata](../../../app-android/gradle/verification-metadata.xml), [rebuild comparison](../../../ci/check-reproducible.py). See [Pinned environments and reproducible builds](reproducible-builds.md) for the Linux entry point. |
| Automated checks | [Basic checks](../../../.github/workflows/checks.yml), [Rust](../../../.github/workflows/rust.yml), [Android](../../../.github/workflows/android.yml); see [Testing and acceptance](testing.md) for scope. |
| Android package name | The [application ID](../../../ci/android-package-id.txt) is `com.pigeonsigner.app`, and the test package is `com.pigeonsigner.app.test`. The Kotlin namespace in [Gradle](../../../app-android/build.gradle.kts) remains `org.oms.signer`; source paths and bindings retain that name. |
| CLI and desktop card readers | [oms-cli/src/](../../../crates/oms-cli/src) (`main.rs` dispatches commands); [oms-pcsc](../../../crates/oms-pcsc/src/lib.rs) is for desktop development only and is excluded from the mobile release dependency graph. |
| Rust interface and Kotlin bindings | After changing [oms-ffi/src/](../../../crates/oms-ffi/src), run [scripts/build-android.sh](../../../scripts/build-android.sh) to regenerate and commit `oms_ffi.kt`. **Never edit generated files by hand.** |
| Native libraries, licenses, and fixtures | [app-android/build.gradle.kts](../../../app-android/build.gradle.kts) registers build tasks. Native libraries are output to `app-android/src/main/jniLibs/`; licenses and test resources are generated in the build directory (see [license inputs](../../../ci/data/licenses/README.md)). |
| Regression test entry points | Rust: `crates/oms-core/tests/`, `crates/oms-ffi/tests/` (the software test double [oms-signer-seed-testing](../../../crates/oms-signer-seed-testing/src/lib.rs) is for desktop and tests only). Android: [JVM checks](../../../app-android/src/test) and the [device suite](../../../app-android/src/androidTest/java/org/oms/signer/BindingInstrumentation.kt). |

**Routine build and guard scripts (`ci/`)** (for high-risk or side-effecting scripts, see [Testing and acceptance section 5](testing.md#5-high-risk-or-side-effecting-scripts)):

| Script | Purpose |
| --- | --- |
| `ci/check-all.sh` / `ci/snapshot-test-vectors.sh` | Full pre-commit entry point and read-only snapshot comparison of `test-vectors/` |
| `ci/check-android.sh` / `ci/check-android-toolchain.py` | Android bindings, JVM, lint, builds, and toolchain version checks (manifest: `ci/toolchain.json`) |
| `ci/check-deps.py` / `ci/check-source.sh` / `ci/test-source-guards.py` | Direct dependency allowlist and direction, source safety guards, and their positive and negative self-tests |
| `ci/check-docs.py` / `ci/test-docs.py` | Check local Markdown links, heading anchors, script paths, and key facts (allowlist, language directories, package name), and regression-test path discovery and error reporting in temporary Git repositories |
| `ci/check-localization.py` / `ci/test-localization.py` | Language resources, hard-coded text scanning, and their positive and negative self-tests |
| `ci/check-package.py` / `ci/test-package-guards.py` / `ci/check-reproducible.py` | Package content checks, production signature checks, positive and negative cases, and reproducible-build comparison |
| `ci/regtest-e2e.sh` | Offline Bitcoin Core public-seed signing and resumption end-to-end flow |
| `ci/prepare-licenses.py` / `ci/prepare-binding-fixtures.py` / `ci/prepare-qr-fixtures.py` | License and public test resource generators invoked by Gradle |
| `ci/external_fixture_sources.py` / `ci/keycard_fixture_sources.py` / `ci/test-keycard-regtest.py` | Pinned source verification and offline preflight regression |

See [Quick start](quick-start.md) for environment setup and [Testing and acceptance](testing.md) for acceptance and check levels.
