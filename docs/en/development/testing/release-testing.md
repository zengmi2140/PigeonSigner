<!-- source-sha256: fadb2d8dbc528e02cc30c1c9d12ab2c06df8e8deee7fea2aaac9e863e9644212 -->

# Release acceptance

> **Audience**: Developers and release maintainers responsible for building, verifying, and distributing Android packages.

Follow [section 4](#4-public-distribution-checklist) for every release. Repeat automated checks, build comparisons, and production package verification for each version. Determine feature acceptance scope under [section 3](#3-regression-by-change-and-evidence-reuse); directly reuse qualifying evidence for unaffected features.

## 1. Build artifacts and reproducible builds

### Build artifact purposes

The application ID is pinned by `ci/android-package-id.txt` to `com.pigeonsigner.app` (test package `com.pigeonsigner.app.test`); the retired package `org.oms.signer.redesign` is prohibited. The repository has five APK build artifact types. Never mix them up:

| Artifact / suffix | Build method | Signing key | Purpose | Prohibited use |
| --- | --- | --- | --- | --- |
| `debug/PigeonSigner-debug.apk` | `sh scripts/build-android.sh` or `assembleDebug` | Developer machine debug key | Daily development, emulator and Debug test suite | Must not be distributed to users or used with real assets |
| `0.1.0-keycard-bip86-acceptance` (Debug) | `-Poms.keycardBip86Acceptance=true assembleDebug` | Developer machine debug key | Keycard BIP86-specific Debug acceptance in an isolated artifact directory (the Rust feature is empty; product builds already enable `P2TR` by default) | Must not be treated as a release candidate; `check-package.py` rejects this suffix |
| `release/PigeonSigner-release-unsigned.apk` | `./ci/check-all.sh` or ordinary `assembleRelease` | **Unsigned** | Reproducible-build baseline, package-content guard checks, and production signing input | Cannot be installed directly or used directly as an installable internal package |
| `0.1.0-release-test` (Release) | `-Poms.releaseTest=true assembleRelease` | Developer machine debug key | Internal device Release regression and point-to-point internal testing by the project maintainer (loads the test keep rules in `proguard-release-test.pro`) | Must not be publicly released or used with real assets; both ordinary candidate and production signature checks in `check-package.py` reject this suffix |
| Production certificate-signed release APK | Sign the checked ordinary unsigned candidate APK with the production certificate | Production release certificate (held by the project maintainer) | Public distribution after section 4 checks pass | Must not be made publicly downloadable without approval |

### Unsigned candidate

Run the following in order on the same clean source commit; stop delivery if any step fails. Set tool paths according to [Quick start](../quick-start.md) and run subsequent commands in the same terminal.

Archive the unsigned APK first, then compare rebuilt results. See [Internal test package delivery](#internal-test-package-delivery) separately if an internal test package is needed.

```bash
./ci/check-all.sh &&
mkdir -p build/reports &&
archive=$(mktemp -d build/reports/candidate.XXXXXX) &&
release=app-android/build/outputs/apk/release &&
unsigned="$archive/PigeonSigner-release-unsigned.apk" &&
cp "$release/PigeonSigner-release-unsigned.apk" "$unsigned" &&
git rev-parse HEAD &&
shasum -a 256 "$unsigned" &&
python3 ci/check-reproducible.py --out "$archive/reproducible"
```

The script rebuilds separately in two temporary source directories, checks APK bytes, ZIP entries, native libraries, and bindings, and compares them with the unsigned candidate in the original build directory. It reuses development-machine tools and dependency caches and does not prove installation on a fresh machine. Record the source commit and file SHA-256 for the unsigned package; mark certificate fingerprint “not applicable.”

## 2. Production APK signature verification

After obtaining production signing authorization, sign the checked ordinary candidate APK with the production key. Verify the final distributed file against the production certificate SHA-256 fingerprint confirmed in advance by the project maintainer. `APK_PATH` is the path to the file to distribute; `RELEASE_CERT_SHA256` is the 64-digit hexadecimal fingerprint from a trusted production certificate record.

```bash
python3 ci/check-package.py "$APK_PATH" --release-cert-sha256 "$RELEASE_CERT_SHA256" &&
aapt dump badging "$APK_PATH" &&
shasum -a 256 "$APK_PATH"
```

The check verifies package contents, Android APK v2/v3 signatures, and a single signing certificate. It rejects unsigned packages, damaged signatures, debug certificates, mismatched fingerprints, and version suffixes `-release-test` / `-keycard-bip86-acceptance`. Record the final distribution APK's SHA-256, actual signing certificate SHA-256, and package check result. Routine checks use the ordinary unsigned candidate and check package contents only.

## 3. Regression by change and evidence reuse

Use versions actually passed in [evidence](evidence.md) or reviewable [validation records](../testing.md#evidence-and-records) as baselines, and compare all differences through the final commit, including dependencies, build configuration, and shared components. Different features may cite different baselines.

- **Direct reuse**: If existing results cover the target scenarios and conditions and differences do not affect the conclusion, record only the evidence source, coverage, and reason for reuse; do not repeat device, physical-card, or optical flows.
- **Targeted additional validation**: When behavior or validation conditions change, evidence is missing, or impact cannot be determined, validate relevant paths and adjacent flows. Expand scope if impact cannot be isolated, including [full device regression](android-device-testing.md#full-device-entry-point) if needed.
- **Independent verification results**: Record new results under the [independent verification requirements](../../05-development-principles.md#3-verify-every-security-claim-with-an-independent-tool). Simulators and injected frames cannot prove physical-card or optical acceptance. Security-critical changes lacking necessary evidence must not be released, and untested combinations must not be listed as validated.

| Change involves | Select corresponding regression |
| --- | --- |
| Accounts, wallets, or multisig policy | Compare receive addresses 0–2 and at least one change address with Sparrow. Check temporary wallet exit, saved wallet relocking, multisig limited-validation warnings, and unproven change displayed as payment. |
| Transaction validation, authorization, or signing | Compare positive and negative BIP and SeedSigner vectors; check amounts, addresses, fees, rejection after card swap, and interrupted signing resumption. Verify and finalize single-input and multi-input signatures with Sparrow and Bitcoin Core. |
| Scanning, encoding, or card protocols | Obtain applicable authorization under [Hardware-card testing](hardware-card-testing.md), and test affected cards and optical round trips. Cover formats, malformed fragments, capacity boundaries, and single-signature and multisig return according to the [QR specification](../../protocols/qr-codes.md). |
| Devices, secrets, or lifecycle | Check input, erasure, cancellation, focus loss, lock screen, process termination, screenshot and overlay protection according to [Device testing](android-device-testing.md) and the [security model](../../02-threat-model.md#4-secret-handling-and-lifecycle). |

When expanding compatibility, additionally validate signing, language, layout, window protection, and software-rendering fallback for new card, applet, and device combinations. When integrating a new watch-only wallet, physically scan both account export formats, UR `bytes` PSBT, BSMS 1.0, and UR `crypto-output`, checking strict mode and unverified-fee notices. Testnet broadcast requires separate authorization.

## 4. Public distribution checklist

Public source and APK distribution are approved separately. On first publication or relevant configuration changes, verify branch protection, remote required checks, and GitHub private vulnerability reporting, and check [SECURITY.md](../../../../SECURITY.md) accordingly. External review is not a release prerequisite.

Confirm every item in the release record for each version, preserving commands, results, evidence references, untested scope, and approval conclusions.

1. **Freeze the version.** Confirm the repository is public and protection rules and reporting channels work. Record the final commit, application ID, version name and version code; check this release's changes, dependency licenses, and third-party notices.
2. **Build and check.** Run the full `./ci/check-all.sh` and reproducible-build comparison under [section 1](#1-build-artifacts-and-reproducible-builds). Confirm the candidate has no network permission, secret logs, test mnemonics, or fault-injection code.
3. **Confirm regression and approvals.** Distinguish reused evidence from this release's tests under section 3. Confirm each [security-critical change](../../05-development-principles.md#23-review-of-security-critical-changes) has final maintainer approval. After committing changes, recheck from step 1.
4. **Sign and verify.** After obtaining production signing authorization, check the final file under [section 2](#2-production-apk-signature-verification). Verify package name, version, and production certificate; archive APK and certificate SHA-256. Reverify after any file change.
5. **Approve distribution.** Check that the release notes include English followed by Simplified Chinese. Compare the two versions to make sure they cover the same changes, risks, and known limitations. Confirm both Chinese and English READMEs disclose that code was primarily written by AI; release notes need not repeat that disclosure. Both READMEs and release notes must accurately disclose audit status, risk to funds, advice to use small amounts, and actual testing limits. Explicitly state when no independent security audit has been performed. Check the [conditions for real-asset use](../../02-threat-model.md#before-using-real-assets), obtain separate distribution approval from the project maintainer, and publish only the APK matching the verified digest.

## Internal test package delivery

Perform this only when a Release Test package is needed for device regression or internal delivery. Continuing from section 1 in the same terminal, build and verify the developer machine's debug certificate SHA-256. If the certificate changes, first determine why; do not automatically uninstall the existing app.

```bash
"$OMS_GRADLE" -p app-android --offline --console=plain -Poms.releaseTest=true assembleRelease &&
internal="$archive/PigeonSigner-release.apk" &&
cp "$release/PigeonSigner-release.apk" "$internal" &&
git rev-parse HEAD &&
shasum -a 256 "$unsigned" "$internal" &&
apksigner verify --verbose --print-certs "$internal"
```

**Offline comparison.** The internal package has the `-release-test` suffix and cannot be accepted using the candidate entry point of `ci/check-package.py`. The following command calls only two comparison functions from the [device check script](../../../../ci/check-android-device.py); it does not connect to a device or install an APK.

```bash
python3 - "$unsigned" "$internal" <<'PY'
from pathlib import Path
import runpy
import sys

checks = runpy.run_path("ci/check-android-device.py")
candidate, internal = map(Path, sys.argv[1:])
manifest = checks["release_manifest"]
payload = checks["release_payload"]
if manifest(candidate) != manifest(internal, test_build=True):
    sys.exit("Manifest differs beyond the test version suffix")
if payload(candidate) != payload(internal):
    sys.exit("Unexpected APK payload differences")
print("Internal APK comparison passed")
PY
```

Only the version suffix may differ in the manifest. Other ZIP entries are compared by content digest, except signature files, DEX, and R8 baseline profile files. This comparison cannot prove the two packages have identical DEX or that the internal package may be publicly released. Record the source commit, both file digests, internal package certificate fingerprint, comparison result, and untested scope under [Evidence and records](../testing.md#evidence-and-records), and retain this archive. Select targeted USB checks according to the [acceptance scope rules](../testing.md#acceptance-scope-rules); internal delivery does not require full device regression.
