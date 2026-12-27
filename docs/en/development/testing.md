<!-- source-sha256: de25895a74265e0016a11ba54309252c1bc0b2c2ac0060e2bfb92896866c6781 -->

# Testing and acceptance

> **Audience**: Developers, reviewers, testers, and release maintainers.

First configure pinned tools and dependency caches according to [Quick start](quick-start.md). This document is the **sole authority for check levels, the unified entry point, and acceptance scope rules**; [05](../05-development-principles.md) governs security conclusions and independent checks, and [Evidence](testing/evidence.md#compatibility-and-validation-scope) records the validated scope.

## Choose a validation entry point by task

| What I am doing | Where to start |
| --- | --- |
| Documentation-only changes (100% Markdown) | Check links, anchors, and formatting (see [section 1](#1-unified-pre-commit-entry-point) and [section 2](#2-targeted-feedback)) |
| Changing Rust transaction verification | `cargo test --locked -p oms-core`, transaction vectors, and [05 independent checks](../05-development-principles.md#3-verify-every-security-claim-with-an-independent-tool) |
| Changing Android copy / language | `python3 ci/check-localization.py` and [UI language acceptance](testing/android-device-testing.md#5-ui-language) |
| Changing a hardware-card protocol / backend | Applicable card-family vectors, simulator, and authorized physical-card scope; see [Hardware-card testing](testing/hardware-card-testing.md) |
| Changing secret lifecycle / screens | JVM checks and [targeted device lifecycle tests](testing/android-device-testing.md#4-targeted-screens-lifecycle-and-interaction) |
| Preparing a public release | Full `./ci/check-all.sh` and [release acceptance](testing/release-testing.md); select regression by change and verify the production-signed package for every release |
| Delivering an internal candidate | Full `./ci/check-all.sh` and [release acceptance](testing/release-testing.md#internal-test-package-delivery) |

## Evidence and records

Acceptance conclusions fall into three categories and cannot substitute for one another:

1. **Automatically reproducible validation**: `./ci/check-all.sh`, pinned vectors, regtest, and reproducible builds. Record commands, exit codes, and digests.
2. **Independent verification tools**: Bitcoin Core, Sparrow, Ian Coleman, pysatochip, and others, used according to [05 section 3](../05-development-principles.md#3-verify-every-security-claim-with-an-independent-tool). Write each run's raw inputs and outputs to `build/` first; record tool versions, commands, key digests, and conclusions. Commit raw output to `test-vectors/` only if it is read by tests, builds, or generators, or supports a current security conclusion that others can independently reverify programmatically. When committing it, explain its purpose in the directory README and include it in the source manifest or digests. Do not commit screenshots, UI records, or operating procedures.
3. **Manual device, physical-card, and optical validation**: Record device, OS, app, card, and applet versions and actual steps. Treat unrecorded items as untested.

For local development or validation in a fork, retain these records locally; no upstream issue is required. For upstream contributions, provide sanitized validation evidence and results in the PR or related issue, using the format in [Records and judgments](#4-records-and-judgments). Do not add per-task Markdown reports to the repository.

## Acceptance scope rules

These default rules apply to all subsequent development tasks when creating tasks, planning, delivering candidates, and performing acceptance.

1. **Scope testing to the changes during development**: Validate only screens and flows affected by the current code changes and necessary adjacent regression; select cases for shared logic according to actual callers. Tasks should list “change → affected behavior → tests and independent verification.” Delivering an APK or a complete device script does not require visiting every screen.
2. **Regression by impact for releases**: Reuse passed, unaffected feature evidence directly under the [release regression rules](testing/release-testing.md#3-regression-by-change-and-evidence-reuse), and validate only affected or insufficiently evidenced scope. Every release still requires full automated checks and [public distribution checks](testing/release-testing.md#4-public-distribution-checklist).
3. **Physical lock screen excluded by default**: During development, do not schedule acceptance requiring locking or turning off the screen and manually unlocking it. Include relevant cases only for full acceptance or when changes affect lock detection, foreground conditions, lifecycle, or session termination/cleanup, explaining the impact. Continue other checks when personnel are absent; steps excluded by default must not block the task.
4. **Automated checks still apply**: Retain `./ci/check-all.sh`, package checks, and applicable independent checks for independent code submissions, parent issue closure, and candidate delivery. Documentation-only changes and non-final child issues follow [section 1](#1-unified-pre-commit-entry-point) and [section 2](#2-targeted-feedback), respectively. Software lifecycle/cleanup tests are not equivalent to manual lock-screen steps. This rule does not change product lock-screen cleanup behavior or skip or weaken script assertions.
5. **Choose the correct entry point and record honestly**: Use existing individual entry points for targeted acceptance, rather than a full device script for unrelated scenarios. If existing entry points cannot isolate the scenario, explain first and prepare a targeted execution plan. Record what passed, relevant items still untested, and scope excluded by these rules. Unrelated excluded items are neither task to-dos nor closure prerequisites and are not recorded as passed. When citing evidence, specify its version and scope.

## 1. Unified pre-commit entry point

Run from the repository root:

```bash
./ci/check-all.sh
```

Manage **quick development feedback** separately from the **minimum pre-commit gate**. Match the following table from top to bottom; the first applicable condition determines the minimum. Parent issue closure, a project maintainer's full-check requirement, and similar conditions take precedence even when the final change is Markdown only.

| Change and task type | Minimum pre-commit gate |
| --- | --- |
| **Parent issue closure** (last child issue or closure merge) | Full `./ci/check-all.sh`. |
| **Building or delivering an internal candidate APK, running [full device regression](testing/android-device-testing.md#full-device-entry-point), preparing public release, or full checks requested by the project maintainer** | Full `./ci/check-all.sh`. |
| **Markdown-only changes** (no code, scripts, configuration, test vectors, or generated artifacts) | Run `python3 ci/check-docs.py`. Check local links, heading anchors, script paths, and key facts; separately verify changed command arguments and rules. |
| **Non-final child issue under a parent issue** (no full-check condition triggered) | Run affected checks and general guards under [section 2](#2-targeted-feedback); state in delivery that full checks were not run and complete them at parent issue closure. |
| **Other changes** (including independent code, script, configuration, or test-vector tasks) | Full `./ci/check-all.sh`. |

Comment-only changes in source or scripts are checked according to the file type. Documentation comments on UniFFI exports may change bindings and checksums; check generated artifacts as for FFI changes. When changing check scripts, also test their own positive and negative cases.

Targeted device checks selected by impact during development do not themselves trigger the full entry point; follow any explicit prerequisites for specialized cases. If a task does not say whether it is an intermediate step of a parent issue, treat code/script/configuration work as an independent issue by default.

The steps in `ci/check-all.sh` are authoritative; after it passes, the same commit does not need its Cargo commands repeated individually. The script runs locally only; PRs must provide actual results.

| Entry point | Scope | Exclusions |
| --- | --- | --- |
| `cargo test --workspace --locked` | Existing Rust vectors and software test doubles | Ignored physical-card cases, Android devices, NFC/optical |
| `sh ci/regtest-e2e.sh` | Public test seed three-input signing, interrupted resumption, Core finalization and testmempoolaccept | Phone path, physical cards, testnet broadcast |
| `sh ci/check-android.sh` | Android toolchain, bindings, JVM, lint, builds, and package guards | USB, physical NFC, actual QR scans |
| `python3 ci/check-android-device.py --out …` | Debug/Release regression on one authorized USB phone and Core/Sparrow export checks | Test doubles cannot prove real NFC; not a phone optical round trip |
| `python3 ci/check-reproducible.py --out …` | Rebuild and compare unsigned candidate APK in two clean source directories | Release signing, devices, and manual acceptance |

`ci/check-android-toolchain.py` checks tool versions exactly against `ci/toolchain.json`; the JDK must equal the exact manifest version, not merely the major version. Gradle's `buildRust` task declares `ci/toolchain.json` and `rust-toolchain.toml` as inputs and rebuilds native libraries when they change. Add new pinned inputs affecting native builds to the task declaration as well.

### GitHub Actions coverage

Once Actions is enabled, PRs targeting `main` and pushes to `main` are checked as follows. Rust core checks and Android Release builds can also be run manually.

- [Basic checks](../../../.github/workflows/checks.yml) verify toolchain declarations, documentation, Android localization, and source rules, and run guard and vector-source self-tests.
- [Rust core checks](../../../.github/workflows/rust.yml) run when the Rust workspace, toolchain, test vectors, dependency check scripts, or this workflow change. They check workspace formatting, dependency boundaries, and security advisories; run workspace Clippy, tests, Keycard vector-source self-tests, and BIP86-specific FFI tests. Dependency review also runs weekly.
- [Android Release build](../../../.github/workflows/android.yml) runs when the Android app, Rust workspace, build scripts, container definitions, test vectors, `ci/`, or this workflow change. It checks bindings in the [pinned Docker environment](reproducible-builds.md#1-pinned-docker-environment), uses the same `jvmChecks` entry point as locally, builds an unsigned Release APK, runs lint, package checks, and package-guard self-tests, and uploads the APK and reports.

Rust and Android jobs compare test-vector snapshots before and after checks to prevent tests rewriting baselines. Workflows use read-only repository permissions. Results cover only the listed items; select local pre-commit checks using the table above. Workflows do not produce production-signed packages or run Bitcoin Core regression, device, physical-card, or camera acceptance.

The digest check covers matching paths under `docs/zh-CN/` and `docs/en/`, plus the CONTRIBUTING and SECURITY pairs at the repository root. When a Chinese source changes, update its English translation. After reviewing the translation, record the SHA-256 digest of the Chinese file in the `source-sha256` comment on the first line of the English file. A missing or outdated translation triggers a warning. A missing source or malformed digest fails the check. Never update the digest alone.

The documentation script also checks risk notices and navigation in the Chinese and English READMEs, policy resources in each language, Gradle artifact names and versions, and backticked commit IDs immediately following “基线” or “提交” in the [Chinese test records](../../zh-CN/development/testing/evidence.md). A shallow clone can validate only commit ID format. The script does not judge translation semantics, actual signing state, or applicability of evidence to a new version.

## 2. Targeted feedback

For quick development validation, or when a task **clearly is a non-final child issue under a parent issue (and does not deliver an APK)**, run the following targeted checks and general fast guards according to the change:

| Change | Required targeted checks (including general guards) | Deferred to parent issue closure |
| --- | --- | --- |
| Markdown only | `python3 ci/check-docs.py`; confirm discovery and actual check counts agree | Determine whether full checks are required under section 1 |
| CI scripts or configuration | Affected checks and regression tests (for documentation checks run `python3 ci/test-docs.py` and `python3 ci/check-docs.py`), plus `python3 ci/check-deps.py`, `sh ci/check-source.sh`, `python3 ci/test-source-guards.py` | Remaining full checks |
| Rust-only changes | `cargo fmt --all --check`, `cargo clippy --workspace --all-targets --locked -- -D warnings`, `cargo test --locked -p <crate>` for affected crates, plus `python3 ci/check-deps.py`, `sh ci/check-source.sh`, `python3 ci/test-source-guards.py` | Full Android build, `regtest-e2e.sh` |
| FFI / Android | For FFI changes first run `sh scripts/build-android.sh --check-bindings`; for Android changes run affected Gradle `*Checks` incrementally (without `clean`); **also required**: `python3 ci/check-deps.py`, `sh ci/check-source.sh`, `python3 ci/test-source-guards.py` | `gradle clean`, `assembleRelease`, Android `lint`, package guards |

When a non-final child issue involving code, scripts, configuration, or test vectors omits full checks, the response or issue/PR must state the parent issue number, actual targeted check and guard results, and that `./ci/check-all.sh` was not run and will be completed at parent issue closure.

Common targeted commands:

```bash
cargo test --locked -p oms-core
cargo test --locked -p oms-ffi
"$OMS_GRADLE" -p app-android --offline --console=plain \
  sessionChecks accountChecks reviewChecks signingChecks lifecycleChecks
```

Android JVM tests are explicitly registered JavaExec `*Checks` tasks; ordinary Gradle `test` or `testDebugUnitTest` does not mean these assertions ran. [ci/check-android.sh](../../../ci/check-android.sh) is authoritative for the full task list.

See each `test-vectors/` subdirectory README and `sources.json` for test-data sources. New expected results require approval under 05; do not use OMS output to generate its own expectations.

## 3. Specialized acceptance

Specialized documents maintain their own commands, prerequisites, and evidence boundaries. Select entry points for the affected scope, applying the [acceptance scope rules](#acceptance-scope-rules), and record conclusions under [section 4](#4-records-and-judgments).

| Change involves | Entry point |
| --- | --- |
| Installation and test packages, full device regression | [Android device testing section 1](testing/android-device-testing.md#1-device-preparation-and-full-regression) |
| Single-signature/multisig accounts, signature exports and Core and Sparrow checks | [Android device testing section 2](testing/android-device-testing.md#2-single-signature-multisig-and-export-checks) |
| Card initialization, reset, Keycard setup and other `:session` screens | [Android device testing section 3](testing/android-device-testing.md#3-card-flows-and-session-process-suites) |
| Startup notice, wallet, review, PIN, lifecycle, and cross-process back | [Android device testing section 4](testing/android-device-testing.md#4-targeted-screens-lifecycle-and-interaction) |
| UI copy and language switching | [Android device testing section 5](testing/android-device-testing.md#5-ui-language) |
| Screenshot protection for secret screens | [Android device testing section 6](testing/android-device-testing.md#6-screen-capture-protection) |
| Desktop physical cards, credential preparation, phone physical optics | [Hardware-card testing section 1](testing/hardware-card-testing.md#1-physical-cards-and-optical-tests) |
| Satochip protocol, initialization, reset, entropy mixing, and simulator | [Hardware-card testing section 2](testing/hardware-card-testing.md#2-satochip-dual-version-acceptance-entries) |
| Keycard sources, vectors, desktop probe, signing, and wallet setup | [Hardware-card testing section 3](testing/hardware-card-testing.md#3-keycard-pinned-source-entries) |
| Internal candidates and reproducible builds | [Reproducible builds](testing/release-testing.md#1-build-artifacts-and-reproducible-builds), [internal test package delivery](testing/release-testing.md#internal-test-package-delivery) |
| Production signing and public release | [Release acceptance sections 2–4](testing/release-testing.md#2-production-apk-signature-verification) |

## 4. Records and judgments

Record targeted Android device results separately by device, OS, build type, and actual case. Distinguish window flags from actual system screenshots, offline-state fixtures from real network changes, and camera toggles from actual QR scans. If session assertions pass but process exit or language restoration fails, record each result and leave the whole item pending revalidation. Targeted passes cannot replace required full device regression.

For profile acceptance, separately identify whether the app's original database or an isolated directory, system authentication or a test double, and app keys or temporary keys were used. Record whether app lock was enabled and saved wallets existed when the screen turned off, and whether the app required authentication again after phone unlock. When non-empty protection rejects a write, record only that the protection check worked; additions and subsequent reads/writes remain untested. Migration and reconstruction of isolated profiles do not cover upgrade of an older installation or in-app confirmed reconstruction. See [Profile storage and system authentication](testing/android-device-testing.md#profile-storage-and-system-authentication) for steps.

See [Evidence](testing/evidence.md) for observed results and [Android device testing](testing/android-device-testing.md) for review entry points. When reusing evidence, check whether relevant code or test conditions changed.

For upstream contributions, use the four-section [CONTRIBUTING](../../../CONTRIBUTING.md#4-submission-review-and-handoff) format in the PR or related issue to record commands and exit results, source commit and workspace differences, relevant public vectors, device/card/tool versions, package digest, omitted checks, and known limitations. Leave unfinished checks pending and judge delivery against task acceptance conditions; do not claim complete feature acceptance after omitting relevant device tests.

**General evidence boundary**: Software doubles, scripted cards, simulators, and pinned vectors prove only their respective software coverage, not physical NFC, phone optical round trips, or physical-card behavior. Record those separately on devices and physical cards; unrecorded means untested. Initialize, erase, enter PINs, or perform other physical-card operations only after the device/card owner explicitly authorizes the target card and specific operations.

See [PSBT vector instructions](../../../test-vectors/psbt/README.md#signature-verification-vectors) for limits of signature verification: Sparrow accepts equivalent high-S signatures and cannot prove low-S; single-file acceptance retains the unfinalized representation, while transaction execution is judged by the regtest end-to-end flow.

Record existing `cargo deny` duplicate transitive dependency or unmatched allowance warnings separately from failures; investigate new warnings without weakening guards. All tests must use no real funds; testnet broadcast requires separate authorization from the project maintainer.

## 5. High-risk or side-effecting scripts

For routine build, guard, and fixture script purposes, see the `ci/` source and [Code navigation](code-navigation.md#4-desktop-tools-builds-and-routine-scripts). The following scripts **rewrite pinned test assets, install/force-stop phone APKs, or access physical hardware cards**; check arguments and authorization scope before running them:

| Script | Side effects and boundaries |
| --- | --- |
| `ci/regtest-single-sig.py` | **Rewrites repository files**: overwrites `test-vectors/bip/single-sig-accounts.json` and `test-vectors/psbt/single-sig-core.json`; do not run for routine regression. Regeneration requires approval under 05. |
| `ci/check-android-device.py` | Installs or replaces product and test APKs on an authorized USB phone and force-stops the product process at the end. |
| `ci/check-card-exports.py` | Drives a host Satochip 0.16 simulated card over a temporary local ADB socket and operates an authorized device. |
| `ci/satochip-regtest-e2e.py` / `ci/satochip-reference.py` | Access authorized dedicated Satochip test cards; do not initialize cards or guess PINs, and pass PINs only through a private pipe. |
| `ci/keycard-regtest-e2e.py` | Accesses an authorized dedicated Keycard test card. Use a separate `--out` each time and specify `--case` for the [authorized scenario](testing/hardware-card-testing.md#keycard-signing-and-independent-verification); omitting it runs all cases by default. Enter PIN only via hidden pty input. |
| `ci/inspect-satochip-status.java` | Read-only ACR39U/Satochip `SELECT` and `GET STATUS` probe; requires authorization for the reader and card. |
