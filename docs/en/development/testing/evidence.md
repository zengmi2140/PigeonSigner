<!-- source-sha256: 142e017dda47bbca20ab47d2d5e59d771234c8ea4dd3f9d893e8b403b687367a -->

# Acceptance evidence

> **Audience**: Developers and reviewers checking product compatibility, reusing existing test results, or evaluating candidate versions.

## 1. Scope and acceptance baseline

Record manual confirmation, automated checks, and independent checks separately under the [acceptance principles](../../05-development-principles.md#1-acceptance-principles). Before reuse, check code, package name, variant, device, card, and tool versions under the [release regression rules](release-testing.md#3-regression-by-change-and-evidence-reuse). Manual records without a specified version support only the scenarios described; do not assume they used the same APK as the full verification suite.

Retain only evidence supporting current conclusions. Updates must state the commit baseline or artifact digest, environment, operations, results, independent verification, and exclusions. Manage commands and raw logs under [Evidence and records](../testing.md#evidence-and-records). The card operation records below do not authorize retesting; retesting must follow [physical-card authorization and risk levels](hardware-card-testing.md#index-by-operation-risk).

### Compatibility and validation scope

Phone testing covers only specified combinations on one physical Android 16 (API 36) phone. Emulator, desktop reader, and phone physical-card results are listed separately and are not extrapolated to other devices or versions.

| Area | Validated scope | Limitations |
| --- | --- | --- |
| Satochip | Two simulator versions and desktop PC/SC cross-verification; on a physical Android 16 test phone, 0.12 initialization and writing / single-signature / card-removal resumption and 0.16 P2TR card-removal resumption ([record](#5-phone-physical-card-signing-and-identity-checks)). The project maintainer separately confirmed [0.16 blank-card PIN setup and factory reset](#7-cross-card-recovery-and-exception-handling) passed. | Dedicated desktop reader disconnection tests skipped |
| Keycard | Desktop PC/SC and physical Android 16 phone initialization, P2TR card-removal resumption, native P2WSH 2-of-2 optical co-signing, multisig exceptions, and independent offline Core 31.1 verification ([record](#manual-phone-tap-acceptance-record)) | Self-signed test card used. Both 4.0 and 4.0.1 report `0x0400`, which cannot distinguish patch versions. |
| Credentials and recovery | Dual-applet selection, signing after PIN change, wrong-card rejection, NFC identity checks, and backup recovery across card types ([record](#phone-nfc-identity-checks)) | Physical-card PUK unlock and deliberately induced disconnection during writing/reset skipped; UI rejection is not a phone NFC packet capture. |
| QR and watch-only wallets | QR interoperability with Sparrow, BlueWallet, and Nunchuk. Sparrow additionally tested 4,710/8,303-byte BBQr reception, 4.9 KB UR return at three levels, 8.6 KB at high/medium levels, and offline Core verification ([record](#6-watch-only-wallet-and-qr-interoperability)) | BBQr/Specter have no unique message identifier; 8.6 KB low level exceeded practical duration and was not tested. |
| Android | Full Debug and Release Test physical-device gates, bilingual UI, isolated profiles, window protection, and equivalent device-replacement recovery exercise on a physical Android 16 phone; targeted API 32/37 emulator checks ([record](#3-android-device-and-os-compatibility)) | Other physical models, older Android physical devices, and software-rendering fallback not covered. |
| Build | Full macOS development chain, `./ci/check-all.sh`, and two-directory reproducible build ([record](#2-full-verification-suite-and-reproducible-build)) | Record does not cover a fresh machine, other platforms, or production distribution certificate. |

## 2. Full verification suite and reproducible build

Product baseline `5940598`. Test-side fix commit `551fd8d` and `keycardregistry` main-process migration commit `9c6cc1f` do not change product source.

- `./ci/check-all.sh` passed (all Rust checks, Clippy, tests, `cargo deny`, dependency and source rules, localization, documentation, `regtest-e2e.sh`, and `ci/check-android.sh`).
- Two independent clean rebuilds by `ci/check-reproducible.py` matched the unsigned candidate APK byte for byte, SHA-256 `99a45c155975248e8018a3978cf880fce7bd3786c5f0ca5e45f565de67332bb8`.
- Full Debug and internal Release Test physical-device gates passed on a physical Android 16 phone (24 suite cases + 56 `lifecycle` cases including physical `screen-off` + 7 `check-card-exports` cases per variant). Also passed `keycardsetup 0` (Release) and main-process `keycardregistry 0` (Debug and Release, preserving existing device cards). Raw logs are retained only locally under `build/reports/` on the test machine (not distributed with the repository).

The application ID at that baseline was `org.oms.signer`. The renamed `com.pigeonsigner.app` can coexist with the old app; an in-place upgrade record does not prove migration across package names. See [Device preparation](android-device-testing.md#1-device-preparation-and-full-regression) and [Reproducible builds](../reproducible-builds.md#6-reproducible-builds-and-official-apk-verification) for verification.

## 3. Android device and OS compatibility

**Targeted physical Android 16 device record (API 36, internal Release Test)**

`singlesig 0` (P2PKH) had passed earlier. The following 12 additional cases passed on code baseline `3ab429d`.

| Entry point | Count | Validated scope |
| --- | ---: | --- |
| `ci/check-host-process.py singlesig` cases 1–4 individually | 4 | P2SH-P2WPKH, P2WPKH, and P2TR DEFAULT and ALL account export, receive and change verification, review through tap-to-confirm, and QR encode/decode round trips |
| `ci/check-host-process.py multisig 0` | 1 | Multisig account, policy confirmation, address, and transaction review through tap-to-confirm |
| `ci/check-card-exports.py` | 7 | Physical device connects over ADB to a host Satochip 0.16 simulator. Single- and two-input exports passed offline Bitcoin Core merge, analysis, and finalization. Each of five single-signature types used three inputs; exports passed Sparrow and Core verification. Corrupted signature and unsigned replacement samples were rejected. |

`multi` in the logs means two inputs; for physical-card multisig see the [phone tap record](#manual-phone-tap-acceptance-record).

### Targeted and lifecycle testing on a physical Android 16 device (API 36)

- **UI and language.** Debug passed targeted checks of Chinese and English home, settings, wallet details, card prompts, and error screens at 360 dp and 1.3 font scale. Internal Release Test passed the English settings screen, Chinese and English card prompts, navigation, and some secure-window assertions.
- **Sessions and cleanup.** After pressing Home in Debug, the mnemonic screen (level A) terminated the session, the PIN screen (level B) retained the session and cleared the entered PIN, and the review screen (level C) retained the original session. Also verified mnemonic screen recreation, explicit temporary-wallet exit and background cleanup, and cold-start state after session termination.
- **Initialization and wrong cards.** Debug and internal Release Test both passed mnemonic review, retest after incorrect entry, and accessibility checks of display and re-entry screens using public fixtures. Scripted-card cases verified rejection of a 0.16 card substituted after first-tap identification of Satochip 0.12, and rejection of an identity-mismatched card in Keycard credentials. See [identity records](#phone-nfc-identity-checks).
- **Camera and offline notices.** Debug verified navigation to settings after camera permission denial, return and rescan after permission, repeated toggles and failure recovery. Resource sampling over 10 toggle cycles met case limits. Offline notices were checked using public state fixtures, without changing the actual network.
- **Physical screen-off.** Internal Release Test passed seven screen-off checks with app lock disabled. Old sessions on backup input, passphrase input, and mnemonic display screens exited. Scan, review, and reauthorization screens restored their original sessions. The signing PIN screen retained its session, cleared entered digits, and displayed a new keyboard. Cold starts after each case had no session residue.
- **App relocking.** With no saved-wallet rows on home, enabling app lock required system authentication on cold start. Canceling remained on the locked screen; reauthentication opened home. After physical lock and phone unlock, the app required authentication again. Debug also used Android KeyInfo to verify TEE hardware protection, authentication requirement, and 30-second validity for the profile wrapping key.
- **Authentication with existing wallets (manually confirmed by the project maintainer).** Wallets were accessible after system authentication; managing wallets within the same foreground session did not require repeated authentication. Canceling authentication prevented wallet access; after screen-off and phone unlock the app required authentication again.

### Isolated profile tests (physical Android 16 device, Debug)

- **Real system authentication.** Used a separate directory, separate hardware wrapping key, and public Signet test wallet. Three processes respectively authenticated and created, read back and renamed, and read back again. Profile ID, account, card binding, and color slot remained consistent; ciphertext changed after renaming.
- **Simulated authentication.** Used temporary TEE-backed AES and HMAC keys to check sorting, reconstruction after corruption, and rewriting. Tampered authentication tags, ciphertext, versions, and protection-mode flags were all rejected. This does not cover replay of valid old ciphertext; see [02 section 3.2](../../02-threat-model.md#32-public-wallet-profiles-saved-on-the-phone).

### Additional manual phone tests by the project maintainer

- **Profile retention and reconstruction.** Existing wallet profiles survived repeated in-place upgrades. The project maintainer also confirmed successful reconstruction and re-enrollment in the actual app after profile corruption. These results do not cover uninstall data removal or cross-device recovery.
- **Equivalent device-replacement recovery exercise.** After uninstalling and clearing app data on the physical Android 16 test phone, the project maintainer reinstalled, tapped the original test card to recreate the wallet, and confirmed normal wallet addresses and transactions. This simulated replacement by clearing and reinstalling on the same phone; it did not cover a different model and did not separately record card type or watch-only-wallet reconstruction steps. Recorded as passed on the project maintainer's confirmation.
- **Wallet management.** Added two test wallets, renamed and reordered them; names and order persisted after app restart.
- **Offline gate.** Enabling Wi-Fi during signing terminated the session; the original transaction could not continue after restoring offline state.
- **Window protection.** Sensitive screen captures and recent-task previews exposed no sensitive content. Split-screen protection behaved as expected, but system refusal of split screen was not distinguished from app termination of the sensitive session. Screens were not checked frame by frame; actual overlay operation was not separately recorded.

### V2 format regression

`walletProfileRegistryChecks` retains two pinned samples generated with public test keys by the wallet wrapping code at commit `194dc4f`. The new implementation passed decryption checks for V2 samples with app lock both disabled and enabled. Twelve public test data sets also checked cross-version compatibility of profile wrapping before and after the change. This validates format compatibility; it did not read profiles on users' phones.

### API 32 and API 37 targeted language checks

The bilingual acceptance record for commit `7748af83` summarizes checks on two isolated emulator versions. Together they cover upgrade from an older version without preferences, `en`, `zh-CN`, `es+zh-CN`, `zh-TW` fallback, first system preference changes, manual selection in both directions, consistency across both processes, 360 dp and 1.3 font scale, session recreation, and Release screen-level `FLAG_SECURE`. Setting and clearing system app language applies only to API 33 and later. These records cannot be extrapolated to physical devices.

### Isolated API 37 emulator tests

- **Signing interruption** (`--phase 3`). Debug and internal Release Test used a Satochip 0.16 simulator; after verification of the first signature in a two-input transaction, each case canceled, backgrounded, recreated the UI, force-stopped, or disabled Airplane mode. Cancel discarded the transaction; backgrounding retained verified progress and cleared authorization; loss of offline conditions terminated the session process. Cold starts after each case had no residue.
- **Recents and scanning.** In Debug `recents` cases 1, 6, and 7, entering recents terminated the mnemonic display session, cleared input and showed a new keyboard on the signing PIN screen, and restored the scan screen's original session. In `backup_rejection`, Debug and internal Release Test displayed an error after injecting synthetic numeric frames in backup format; the accessibility tree contained no test marker, transaction review was not entered, and rescan succeeded. No optical scan was used.
- **Wallet profiles.** A corrupted test file triggered a read failure screen and second confirmation before clearing. Emulator key checks reported software keys; actual wallet saving timed out and remained on the error screen after confirmed reconstruction. The emulator could not validate the success path; see the physical-device manual result above.

### Window protection sampling

API 37 internal Release Test used hardware-accelerated windows. System window state confirmed `HIDE_NON_SYSTEM_OVERLAY_WINDOWS` on both the main entry and separate session. Four suites, `cardinit 0`, `cardinit 1`, `keycardcredentials`, and `singlesig 0`, passed window-flag assertions covering card generation, import, credentials, and transaction screens.

Ordinary screens showed visible content in system screenshot spot checks. The initial spot check read flags only before screenshots; once each in import and credential flows it read a protection flag but the screenshot was not black. The retest checked the same window before and after each screenshot and counted only samples with `FLAG_SECURE` both times: content areas were entirely black in 122 import frames and 2 credential frames. Frames whose flag changed during transitions were not judged. Window flags and samples cannot prove masking on every screen, actual overlay hiding, or recent-task thumbnail safety. When freeform windows were requested, the system still reported `nonResizable` and `fullscreen`; this emulator did not cover multi-window.

## 4. Desktop physical cards and independent verification

Code baseline `355ead3`; macOS, ACS ACR39U, PC/SC, offline Bitcoin Core 31.1 regtest. Sparrow 2.5.2 was used for headless signature verification. The table lists combinations that actually passed.

| Physical card and applet | Accounts and writing | Signing and independent verification |
| --- | --- | --- |
| Satochip 0.12 / Applet 0.5 (dual-applet Java Card) | Preserved original wallet, restored identity with two PIN-free handshakes, created a separate profile | BIP84 P2WPKH single- and three-input ECDSA. Cross-verification with pysatochip 0.12.6 and Rust passed. |
| Keycard 4.0 / `0x0400` (same dual-applet Java Card, self-flashed and self-signed identity) | Main applet and IdentApplet certificates matched; v2 handshake and encrypted status read passed. Wrote a public test key to an empty wallet with an existing PIN and checked account and child public keys. | BIP86 two-input signing, simulated interruption after the first signature of a four-input transaction and resumption on the same card, and native P2WSH 2-of-2 two-input transaction all passed Sparrow signature and Core verification. The other multisig party used an independent test signer with a different public key. |
| Satochip 0.16 / Applet 0.1 (Java Card, preset-PIN test card) | Checked identity with PIN set and no seed, imported the public M7 vector once and read it back, and created a separate profile. No SETUP sent. | BIP84 single- and three-input ECDSA passed pysatochip 0.18.5 and Rust cross-verification. BIP86 two-input Schnorr also passed Sparrow signature and Core verification. |

- **Verification scope.** Core finalized the above transactions and passed `testmempoolaccept`; none was broadcast. Both Satochip versions' BIP84 checks covered three receive addresses, one change address, and rejection of corrupted signatures. Independent reference tools and Rust compared master fingerprints, account tpubs, public keys and chain codes for three derivation paths, and verified signatures.
- **Card state.** Satochip 0.12 and self-signed Keycard 4.0 applets on the dual-applet Java Card could each be selected and communicate. The project maintainer issued the Keycard identity; the official CLI does not trust its CA. Signature verification passed after pinning the full identity public key. Both test cards retained their wallets and original PINs; retry counts did not decrease. Public test keys must not receive real assets.
- **Simulated-card review.** `cardIdentityChecks` loaded both 0.12 and 0.16 applets, covering saved-profile wrong card without submitting a PIN, disconnect and resume, session PIN cleanup, 0.12 unregistered identity recovery, and card-swap rejection. JVM checks verified late callbacks after cancellation. These do not substitute for phone NFC packet evidence.
- **Reader scope decision.** The project maintainer decided to skip dedicated reader tests. Desktop physical disconnection, card swaps, same fingerprint with different account, T=0 follow-up retrieval, and rerunning newer scripts on the above physical test cards are not current product acceptance items. See [Hardware-card testing](hardware-card-testing.md) for tool usage; unexecuted items are not counted as passed.
- **Retest limitations.** The tests used temporary tooling to connect each card's separate profile and existing signature checks. `CardConnector` 0.12.6 does not support the `card_filter` passed by `ci/satochip-reference.py`; the test temporarily adapted constructor arguments and checked card type. The repository script now chooses arguments according to the constructor signature and supports `--account-file` for each card's separate BIP84 public JSON profile, mutually exclusive with the reset entry point. Seven offline regression cases for both pinned clients and profile reading passed; physical cards were not rerun after revision. That Satochip 0.16 desktop test used the import interface with an existing PIN. For separate manual blank-card PIN setup and factory reset, see [section 7](#7-cross-card-recovery-and-exception-handling).
- **Local evidence.** Raw desktop regression and verification logs are retained only in `build/reports/` on the test machine (not distributed with the repository). External contributors may review within their authorized scope using [Hardware-card testing](hardware-card-testing.md).

Profile selection and signature-field checks in `python3 ci/test-satochip-regtest-offline.py` passed, and Rust physical-card test targets compiled offline. `ci/satochip-regtest-e2e.py` was not rerun against physical cards on that occasion; the above physical-card conclusions rely on the original records.

## 5. Phone physical-card signing and identity checks

### Manual phone tap acceptance record

The project maintainer manually operated the above physical test cards and Sparrow with one physical Android 16 (API 36) phone and confirmed that all four transactions and two exception operations below passed. All four completed account or multisig configuration verification, receive-address comparison, phone scan and review, NFC signing, QR return, and Sparrow finalization.

| Card and applet | Passed transaction | Observations |
| --- | --- | --- |
| Satochip 0.12 (dual-applet card) | P2WPKH single-signature | Selected Satochip on the dual-applet card and signed normally after checking payment address, amount, fee, and change. |
| Keycard 4.0 (same dual-applet card, self-signed identity) | P2TR multi-input single-signature | Selected Keycard on the same card; physically removed it after partial signing, retained progress, and retapped the same card to complete remaining signatures. |
| Keycard 4.0 (same dual-applet card, self-signed identity) | Native P2WSH 2-of-2 multisig | Imported and confirmed multisig configuration on the phone and checked transaction and change. Sparrow recognized the returned partial signature and finalized after the other signer added a signature. |
| Satochip 0.16 (preset-PIN card) | P2TR multi-input single-signature | Physically removed the card after partial signing; progress remained and retapping the same card completed remaining signatures. |

**Exception operations passed.** A wrong card tapped during signing was rejected without an incorrect signature. After canceling authorization, the user could return and start signing again.

**Additional manual tests passed.** The project maintainer signed a multi-input transaction with Satochip 0.12 on the dual-applet card, removed it partway, and completed resumption by retapping the same card. The credentials management flow on the dual-applet card also correctly selected both Satochip and Keycard. PIN change, re-identification, and signing were completed on a dedicated test card. The specific card and applet for the PIN change were not recorded; do not infer current credentials of other applets or coverage of every model.

**Evidence boundary.** The four early phone transaction results come from manual confirmation by the project maintainer; individual APK digests and input counts were not recorded. The native P2WSH 2-of-2 multisig transaction returned by phone was supplemented by independent offline Bitcoin Core 31.1 verification below; other phone single-signature cases continue to rely on manual confirmation and Sparrow finalization records. Actual phone card-removal resumption covered self-signed Keycard 4.0, Satochip 0.12, and Satochip 0.16 applets.

**Keycard phone initialization passed.** The project maintainer confirmed successful initialization of a physical Keycard on the phone; repeat acceptance is not planned. Exception operations such as retapping after entropy acquisition failure were not separately recorded.

**Keycard multisig exceptions and independent offline Core verification passed.** The test combined a physical Android 16 (API 36, Signet mode) phone, self-signed Keycard 4.0 test card (public multisig test account `73c5da0a`, `m/48h/1h/0h/2h`), Sparrow optical scan-back, and offline Bitcoin Core `31.1.0` regtest (`networkactive=false`, `connections=0`). The project maintainer confirmed the remaining four phone-side tests passed:

1. After normal 2-of-2 native P2WSH descriptor import, the complete local `tpub` and first three Signet receive addresses matched expected values exactly.
2. A fake descriptor with the same fingerprint but a modified local `tpub` and valid checksum was rejected.
3. A descriptor with a damaged checksum was rejected.
4. A single-input 100,000 sat transaction (external payment 60,000 sat, verified change 39,638 sat, fee 362 sat, `txid` `ff6461c23d5b5b47c81f54d3258fc65a7a93d21ffcb393c9ae2b7da8be57d39b`) was scanned and reviewed on the phone and signed by tapping Keycard. Sparrow optically scanned back the unfinalized 1/2 PSBT (834 bytes, SHA-256 `5da705dc657d0bcc1288f508e3e89091f20275cd1e4cfb78b6b556bef0ec5404`, retaining `witness_utxo`, `witness_script`, `bip32_derivs`, with one 71-byte strict DER `SIGHASH_ALL` low-S signature belonging to `73c5da0a`). After offline Core added the second party's signature, `analyzepsbt` (`next=finalizer`, `is_final=false`), `finalizepsbt` (`complete=true`, `vsize=180`), and `testmempoolaccept` (`allowed=true`, fee 362 sat) all passed. Raw verification output is retained on the acceptance machine at `build/reports/keycard-multisig-optical/core-judge-result.json`; no broadcast occurred.
5. After replacing the configuration with another valid 2-of-2 descriptor, rescanning the old configuration's transaction was invalid and rejected.

### Phone NFC identity checks

The project maintainer confirmed “verify another card” worked on the phone. Wrong-card signing rejection and physical card-removal resumption for three applets rely on the manual records above. The following automated checks supplement protocol behavior; no phone NFC packet capture was performed, and no separate capture or repeat tap is planned within current scope.

| Passed check | Evidence and scope |
| --- | --- |
| First tap and card swap | Reuses Rust `cross_family_probe_tests` and Android `cardIdentityChecks`. First tap is read-only for both versions; an unregistered 0.12 card completes two handshakes on the same tap; a swap on the second tap is rejected before PIN. |
| Remember card after setup | Both simulated applets read back the account after initialization and check card type, registration source, and profile binding. |
| Prevent substitution before writing | Rust `seed_import_to_substituted_satochip_is_rejected_before_pin_or_seed` covers both versions with PIN set and no seed. A mismatch between expected identity and handshake closes the connection without sending PIN or seed to the substituted card. |
| “Verify another card” | Each simulated applet version checks registered and unregistered identities. The registry always contains records and is byte-for-byte identical before and after verification; no PIN or encrypted command is sent, and it cannot proceed to authorization or open a wallet. |
| Failed resumption | Both versions retain session PIN after a recoverable interruption; when a scripted card of the other version is tapped, only selection or status queries are sent, and both Android and Rust clear the session PIN. Normal resumption uses existing checks. |

## 6. Watch-only wallet and QR interoperability

**BlueWallet and Nunchuk QR interoperability passed.** The project maintainer confirmed manual interoperability tests with each watch-only wallet. The large transactions and return times at each level below apply only to the Sparrow test setup.

**Large BBQr and multiple UR optical return levels passed (Android 16 / API 36).** The setup used a physical Android 16 (API 36, Signet mode) test phone, self-signed Keycard 4.0 test card (`73c5da0a`, `m/48h/1h/0h/2h`), Sparrow optical scan-back, and offline Bitcoin Core `31.1.0` regtest (`networkactive=false`, `connections=0`); no broadcast occurred:

- **Official pinned BBQr fixture reception**: `ref_4710` (4,710 bytes, 5 `B$ZP` frames) reassembled in about 3 seconds without crash or hang; mainnet data was blocked as expected because the device was in Signet mode. `ref_8303` (8,303 bytes, 4 `B$ZP` frames) reassembled in about 2–3 seconds without crash or hang; a transaction outside the current wallet was rejected as expected.
- **`tx-4k` signable transaction and three UR return levels** (original 4,902 bytes / 8 BBQr frames, one-input 2-of-2, including complete `non_witness_utxo`, `witness_utxo`, `witness_script`, `bip32_derivs`, `txid` `53172f5d10be6495f287f9fb7a79b1210e66f99b382f628091fd58c43eb0b01f`): High (20–30 seconds, 5,009 bytes, SHA-256 `8909f49789dd69f7551fe64059fbb609bd8a0a51f775e522568c4b8932b3b663`) and medium (about 80 seconds, 5,009 bytes) were byte-for-byte identical. Low (310 seconds, 5,010 bytes, SHA-256 `b3106a102a71869b7427b176a0b796af3b80c8a7cf473157cebae4952adbaeb8`) was independently re-signed, producing a 72-byte strict DER low-S signature (`r=33` bytes); all fields except `partial_signatures` matched high/medium. All three returns remained unfinalized and passed strict DER low-S verification and offline Core co-signing followed by `analyzepsbt`, `finalizepsbt` (`complete=true`), and `testmempoolaccept` (`allowed=true`, fee 362 sat).
- **`tx-8k` signable transaction and high/medium UR return levels** (original 8,624 bytes / 12 BBQr frames, one-input 2-of-2, `txid` `6c1756d9c426764ac7a247f0d8b83d58a7de9ed88bf140e31bdf7b6f934c875a`): High (40 seconds, 8,731 bytes, SHA-256 `323cf580ba0267b24ebfaeafd6e395e27f45f4713d0a2f5bf9fa4a935bbbfefc`) and medium (180 seconds, 8,731 bytes) were byte-for-byte identical. Both remained unfinalized and passed strict DER low-S verification and offline Core co-signing followed by `analyzepsbt`, `finalizepsbt` (`complete=true`), and `testmempoolaccept` (`allowed=true`, fee 362 sat).
- **Limits and records**: The 4.9 KB low level (10 bytes/fragment) took 310 seconds. The 8.6 KB low level was estimated proportionally at about 9–10 minutes, beyond practical manual scanning time, and was not tested; this is recorded as a practical size/time boundary. Raw verification output is retained on the acceptance machine at `build/reports/large-qr-optical/core-judge-result.json`.

## 7. Cross-card recovery and exception handling

**Satochip 0.16 blank-card PIN setup and factory reset both passed.** The project maintainer confirmed completing each physical-card operation successfully. Reuse the manual acceptance results under the [release regression rules](release-testing.md#3-regression-by-change-and-evidence-reuse).

**Backup recovery across card types passed.** The project maintainer confirmed successful recovery from backup to another card type, satisfying the second-card recovery exercise scope. The direction of card types, address index, and post-recovery transaction details were not separately recorded; do not infer all combinations were tested. No repeat exercise is needed.

**Automated evidence for exceptions and recovery.** Passed Rust and JVM checks can be reused, distinguished by operation as follows.

| Operation | Validated behavior | Main entry points |
| --- | --- | --- |
| PIN change and unlock | Rejects sending PIN on identity mismatch; cancellation after submission preserves an unknown outcome, forbids repeat submission, and permits read-only checks and one verification of a candidate new PIN. Keycard unlock vectors cover wrong PUK, unlocked card, and duress-prefix rejection. | `pin_change_tests`, `card_credentials_tests`, `credentials_tests`, `cardPinManageChecks` |
| Initialization and writing | Rejects writes when canceled or not ready; checks identity and account after interruption; read-only check after a lost write response, without automatically rewriting seed. | `initialization_tests`, `keycard_wallet_tests`, `cardInitChecks` |
| Factory reset | Cancellation, rejection of repeated operations, ignoring late responses, retaining a pending-check state after a lost response, and read-only verification. | `factory_reset_tests`, `reset_tests`, `cardResetChecks`, `keycardManageChecks` |

**Additional regression passed.** `cardPinManageChecks` verifies that canceling before sending a PIN-change command clears staged credentials and returns to card overview, a late card-tap channel is closed, and submissions remain zero. `cardResetChecks` verifies that a lost Keycard reset response retains the pending-check marker, that it remains when the first read-only check still finds a nonempty card, and that it clears only after the second check confirms blank. Only one reset command is sent throughout.

## 8. Uncovered scope

Physical-card PUK unlock has not been tested. Forced card locking and physical-card fault injection during credential changes, writing, and reset are deferred. Automation does not prove the final state of a physical card after power loss. These specialized cases are not current manual acceptance items.

See [Compatibility and validation scope](#compatibility-and-validation-scope) for phone physical-card and watch-only-wallet testing. Software-rendering fallback remains unverified. Simulated cards, injected frames, and clearing and reinstalling on the same phone do not prove physical-card behavior, optical scanning, or recovery across phone models, respectively.
