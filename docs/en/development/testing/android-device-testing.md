<!-- source-sha256: 13c1498dfe0b579a2563de1cb727ef34393061e3083da763e5c3058a8d0adb50 -->

# Android device testing

> **Audience**: Contributors and agents performing Android emulator and device acceptance.

Consult the [page flow](../../design/page-flow.md) for entry points, branches, and return locations, and the [UI guidelines](../../design/ui-guidelines.md) for layout, controls, and feedback.

This document covers Android device preparation, full device regression, and targeted entry points for screens, lifecycle, UI language, and screenshot protection. Do not confuse these four execution environments:

| Type | Phone required | Side effects | Entry point |
| --- | --- | --- | --- |
| Software and emulator vector regression | No | Read-only | Section 2 software regression; section 5 JVM resource checks |
| Fixture and vector regeneration | No | **Rewrites `test-vectors/` files**; approval under 05 required first | Section 2 “Regenerate pinned single-signature test assets” and “Independent verification tools and fixtures” |
| Physical-device / Android emulator automation | Yes (authorized USB / emulator) | Installs or replaces product and test APKs; force-stops at end | Section 1–4 `check-*` and `am instrument` |
| Manual UI walkthrough | Yes (isolated Debug test installation) | Confirms pre-use notice on test installation; no physical-card operation | Section 5 “Page language walkthrough” |

Choose entry points under the [acceptance scope rules](../testing.md#acceptance-scope-rules); follow the [unified entry point](../testing.md#1-unified-pre-commit-entry-point) for the relationship between full and targeted checks. Explicit prerequisites for specialized cases remain in force. See [Hardware-card testing](hardware-card-testing.md) for card vectors, simulated cards, and physical-card entry points; see [Release acceptance](release-testing.md) for candidates, five artifact types, and the pre-release matrix. See [main guide section 4](../testing.md#4-records-and-judgments) for test-double evidence boundaries.

Device evidence records the device, OS, app version, actual commands, and uncovered scope. Unless otherwise specified, run `am instrument` entry points on an offline Debug test installation with no real funds, using a test APK matching the product APK and public fixtures only. `$RUNNER` in the commands below is:

```sh
RUNNER=com.pigeonsigner.app.test/org.oms.signer.BindingInstrumentation
```

## 1. Device preparation and full regression

### Installation and test package conventions

Install only Pigeon Signer: `ci/android-package-id.txt` configures package `com.pigeonsigner.app`, with test package `com.pigeonsigner.app.test`. The code namespace remains `org.oms.signer`. The old app `org.oms.signer` can coexist but does not share data. Device scripts read this configuration and verify product package, test package, and instrumentation target before installation.

Internal device testing uses `-Poms.releaseTest=true assembleRelease`: signed with the development machine's debug key, version suffixed `-release-test`, and loaded with separate test keep rules. Ordinary `assembleRelease` produces an unsigned candidate with production keep rules. Before installation record both APK SHA-256 digests, verify manifests differ only by version suffix, and compare ZIP contents except signatures, DEX, and R8 baseline profiles. If signatures differ, determine why first to avoid inadvertently uninstalling the current product. Switching versions does not migrate secrets or wallet state.

### Full device entry point

- **When**: When impact cannot be isolated, full device evidence is needed, or the project maintainer explicitly requests it. For routine releases, reuse results or run affected individual cases under the [release regression rules](release-testing.md#3-regression-by-change-and-evidence-reuse).
- **Prerequisites**: A development phone authorized by the device owner with no real funds and exactly one authorized USB device; enable Airplane mode, disable Wi-Fi and Bluetooth, and complete initial camera permission and other preparation. Prepare host tools required for [scripted-card signature exports](#scripted-card-signature-exports). The script installs or replaces product and test APKs and force-stops the product process at the end. The first run requires network access to cache test APKs:

  ```bash
  "$OMS_GRADLE" -p app-android --console=plain assembleDebugAndroidTest
  "$OMS_GRADLE" -p app-android --console=plain \
    -Poms.releaseTest=true assembleRelease assembleReleaseAndroidTest
  ```

- **Commands**: First rebuild the ordinary unsigned candidate.

  ```bash
  sh ci/check-android.sh
  adb devices
  python3 ci/check-android-device.py --out build/reports/device
  ```

- **Coverage**: Bindings, card error mapping, camera, accounts and review, signature export, `singlesig` 3 (Taproot default account), multisig, `keycardwallet`, `keycardcredentials`, `keycardunknown`, `keycardmanage` 0–2, and lifecycle. Run remaining `singlesig` cases and `keycardregistry`, `keycardsetup`, and `keycardentropy` separately according to impact.
- **Cannot prove**: A missing or unauthorized device causes failure and cannot be recorded as passed after skipping. `ci/test-android-bindings.sh` performs narrower binding checks and cannot replace this entry point.

## 2. Single-signature, multisig, and export checks

See [Evidence](evidence.md#3-android-device-and-os-compatibility) for historical results. In records distinguish two inputs (`multi`) from multisig.

See [04 section 3.4](../../04-interfaces.md#34-singlesig-account-types) for the single-signature account contract and `test-vectors/bip/single-sig-sources.json` for vector sources and digests.

**Read-only software regression without a phone**:

```bash
sh ci/satochip-sim/build-v016.sh check
OMS_REFERENCE_PYTHON="${OMS_REFERENCE_PYTHON:-python3}" \
OMS_SATOCHIP_SIM_CLASSPATH="$(cat /tmp/pigeon-satochip-sim/classpath.txt)" \
  cargo test --locked -p oms-cli --bin oms-cli simulator_single_sig_types -- --ignored --nocapture
OMS_REFERENCE_PYTHON="${OMS_REFERENCE_PYTHON:-python3}" \
OMS_SATOCHIP_SIM_CLASSPATH="$(cat /tmp/pigeon-satochip-sim/classpath-v016.txt)" \
  cargo test --locked -p oms-cli --bin oms-cli simulator_v016_single_sig_types -- --ignored --nocapture
```

**Regenerate pinned single-signature test assets** (rewrites repository files; do not run for routine regression):

> The following script directly overwrites `test-vectors/bip/single-sig-accounts.json` and `test-vectors/psbt/single-sig-core.json`. If regeneration is necessary, obtain approval under [05 section 2.1](../../05-development-principles.md#21-source-approval-for-dependencies-and-test-vectors) first; review after running and update `accounts_sha256` accordingly.

```bash
python3 ci/regtest-single-sig.py
```

The Core entry point generates accounts with pinned external bitcoinjs; Core derives addresses and constructs transactions, and OMS is only the signer under test. All verification nodes are offline. Expected Core, Sparrow, and Ian Coleman versions come from `judges.*` in `ci/toolchain.json`; each entry point checks them before creating output or starting nodes. Record actual tool versions exactly as output. Signature output is acceptance evidence, not expected signature bytes.

The pinned jCardSim/BC combination for 0.16 does not accept an RSA squaring engine with exponent=2. When the original engine is unavailable, the simulator bridge injects a desktop-only adaptation without changing the applet or product implementation; Schnorr signatures are separately checked against the pinned BIP340 reference. Record original-engine unavailability, adaptation, and physical-card conclusions separately.

Select targeted device coverage by account type (three for 0.12, four for 0.16, and unavailable policy) → account export (Sparrow checks script, origin, depth, parent fingerprint, and address) → receive/change verification → transaction review → signature return and Bitcoin Core verification. Also cover account-switch invalidation, cancellation, and resumption after card loss. Initialization, card erasure, and physical lock screen are excluded.

- `python3 ci/check-host-process.py singlesig <0..4>`: After installing matching product and test APKs, check three ECDSA types and Taproot DEFAULT/ALL from public accounts and transaction review through the tap-card screen and cancellation return.
- `python3 ci/check-single-sig-device-exports.py --out build/single-sig-exports <device logs…>`: Use the installed Sparrow library and offline Core to verify actually exported signatures, corrupted negative cases, UR metadata, and finalization. Passing only the version gate does not mean export verification passed.

### Scripted-card signature exports

- **Prerequisites**: Run `sh ci/satochip-sim/build-v016.sh` once on the host to prepare pinned jCardSim and Satochip 0.16 applet; install matching product and test APKs; prepare Core, Sparrow, and JDK 17 as above.
- **Command**:

  ```bash
  python3 ci/check-card-exports.py --serial <adb-serial> --out build/card-exports
  ```

- **Coverage**: Each case creates a new host simulated card; the test APK's `CardChannel` passes APDUs over a temporary local ADB socket. Check wrong PIN, canceled authorization, and PIN cleanup after signing; read `signedPsbt()` only after `signWithCard` returns `EXPORT`. Single-input, two-input (called `multi` in logs), and five single-signature logs from the same run go to corresponding independent verifiers; replace exported fields with the original unsigned PSBT to check rejection.
- **Cannot prove**: Multisig wallet flow.

### Targeted multisig

After installing matching product and test APKs, run `python3 ci/check-host-process.py multisig 0` to check multisig screens and session exit. According to impact, check full descriptor confirmation, risk confirmation and limited validation without an imported descriptor, invalidation of old transactions after configuration change, rejection of incorrect configuration, and preservation of existing signatures.

### Independent verification tools and fixtures

**Side effects and boundary**: Generation scripts below, including `regtest-multisig.py` and `generate-m6-multi.py`, write fixture or vector files. Routine regression can reuse existing fixtures; regeneration is unnecessary. If regeneration is needed, obtain approval under [05 section 2.1](../../05-development-principles.md#21-source-approval-for-dependencies-and-test-vectors) first.

- For multisig transactions, run `python3 ci/regtest-multisig.py` according to [restricted multisig vectors](../../../../test-vectors/psbt/README.md#restricted-multisignature-vectors); offline Bitcoin Core generates and verifies transactions.
- For single-signature two-input integration, use `generate-m6-multi.py` to generate transactions and `judge-m6-result.py` to verify returned signatures according to the [two-input fixture instructions](../../../../test-vectors/psbt/signet-integration/README.md#m6-two-input-manual-integration-fixture).
- Cross-check public accounts and addresses with `test-vectors/qr/check-native-core.py` on an isolated offline Core node according to the [QR vector instructions](../../../../test-vectors/qr/README.md#preparation-and-packaging).

## 3. Card flows and session-process suites

Card initialization, reset, signing, and Keycard setup screens run in the `:session` process. Device checks run the same `BindingInstrumentation` in both processes (the test APK declares `android:targetProcesses="*"`): the entry instance starts home and hands off a one-time transfer; the session instance drives real screens, writes results to `*-status.txt` in the app's private directory, and exits through the product's normal termination path. `am instrument` therefore ends with process exit; the criteria are `INSTRUMENTATION_STATUS: <suite>_checks=PASS…` and `ready=<suite>`.

- **Command**: `python3 ci/check-host-process.py <suite> [start_case]`, default `start_case` 0. USB is the default; `OMS_ADB_SERIAL` selects a device or emulator. Direct invocation example:

  ```bash
  adb -e shell am instrument -w -e suite cardinit -e start_case 0 -e capture_ui true "$RUNNER"
  ```

- **Prerequisite**: Matching Debug product and test APKs installed.

| Suite | Handoff action | `start_case` | Coverage |
| --- | --- | --- | --- |
| `exit`, `background` | Public-fixture temporary wallet | — | After checking home and card tools, exit or background from the independent session's temporary-wallet exit confirmation; check process exit and language restoration. |
| `cardinit` | Initialization session | 0 generate, 1 import, 2–6 Satochip 0.16 | 2–4 card entropy acquired, fallback disabled, and retry after acquisition failure; 5 identifies an unregistered 0.12 scripted card by two handshakes on first tap, then rejects a substituted 0.16 card; 6 returns after card entropy acquisition and ends process. |
| `cardreset` | `CARD_RESET` | 0–3 | 0.12 five rounds and read-only verification of unknown outcome, notification-shade focus loss revokes authorization while retaining screen (2), 0.16 one tap (3). |
| `signing` | `PROFILE_CARD` | 0 single-signature, 1 multisig | Transaction review and tap confirmation gate |
| `singlesig` | `PROFILE_CARD` | 0–4 | P2PKH, P2SH-P2WPKH, P2WPKH, BIP86 P2TR DEFAULT/ALL |
| `multisig` | `PROFILE_CARD` | — | Multisig review and tap entry |
| `review` | `PROFILE_CARD` (mainnet) | — | Review screen; on return from address details, check the same transaction and address remain visible and confirmation gate unchanged, without comparing node pixel positions. |
| `camera` / `account` | `PROFILE_CARD` (Signet) | — | Camera and account screens; account suite checks prompts when a scan matches receive and change addresses. |
| `keycardregistry` | Main-process “My cards” | — | Runs in main process: registry list, details, local removal guarded by associated wallets, and rejection of incomplete markers; retains existing device cards. |
| `keycardsetup` | `KEYCARD_SETUP` | — | Identity-write risk notice, pre-write confirmation, and scripted-card rejection |
| `keycardcredentials` | `KEYCARD_MANAGE` | — | PIN/PUK risk screen, two keyboard entries, PUK transcription, result verification, and wrong-card rejection |
| `keycardwallet` | `KEYCARD_MANAGE` | — | Backup entry, fingerprint, six-digit PIN, write screen, and wrong-card rejection; completion screen checked by `cardinitfinish` |
| `keycardunknown` | `KEYCARD_SIGN` | — | First-tap risk explanation, separate wallet information screen, registry matching, account selection, and PIN; canceling first tap ends session. |
| `keycardmanage` | `KEYCARD_MANAGE` / `KEYCARD_RESET` | 0–2 | 0 management entry and no-identity screen; 1 identified identity and “Use existing wallet” without registry confirmation or factory-reset shortcut; 2 direct reset entry and confirmation screen. |
| `keycardentropy` | `KEYCARD_MANAGE` | — | On-card entropy screen |

The script automatically adds `capture_ui=true` for `keycardunknown` and `keycardentropy`. Session suites do not navigate through the home menu: `entryui` / `startupui` cover entry menus; `entryui` checks only entry menus, card action order, NFC unavailable state, and identity-management visibility. `cardIdentityChecks` covers the Satochip identification screen state machine.

`cardinit 0` includes review, deliberately entering the last word incorrectly, and a full retest. The entry process waits up to 600 seconds for the session result; the full device script reserves 660 seconds for this case, including process exit and language restoration. When running `python3 ci/check-host-process.py cardinit 0` alone, avoid truncating it with a shorter outer timeout. Use `python3 ci/check-host-process.py cardinit 5` to retest card-swap rejection, checking first tap enters the PIN screen and the next tap reports a version mismatch.

Ordinary functional suites select English before the entry process starts the screen; the session process inherits it. UI assertions read string and plural resources and format dynamic accessibility copy with resource parameters. At test end or assertion failure, restore the original app language, preserving the distinction between following the system and explicit selection. Run session suites, permission checks, lifecycle cases, and `host` cases that actively end the process through `ci/check-host-process.py` and `ci/check-product-lifecycle.py`. These scripts create a dedicated language checkpoint for each run, stop the app and restore it after process exit, crash, assertion failure, or timeout. If the test process did not start, an old checkpoint is not read; restoration failure is reported while preserving the original test error.

After directly replacing a Compose screen, wait for dynamic content's accessibility tree to stabilize before checking fields that should disappear from the old screen.

`cardinitfinish` directly drives the home controller in the entry process (session process exit would end instrumentation), checking that only completed initialization displays the completion screen, return home, and reentry into adding a wallet. `cardInitChecks` covers the completion flag; `ci/check-initialization-return.py` covers cross-process return on cancellation. This suite uses synthetic readback results; successful cross-process integration and actual card readback require separate acceptance.

Related targeted JVM checks:

- `"$OMS_GRADLE" -p app-android --offline cardInitChecks`: Cleanup after initialization (public mnemonic removed from Rust backup entries, display buffer zeroed, old pending PIN rejected before card commands, exit on loss of foreground), and mnemonic review and re-verification (state machine shared by 0.12, 0.16, and Keycard).
- `nfcChecks`: New NFC connections set the `IsoDep` timeout to the app-level default wait of 10 seconds before delivery to Rust; explicit settings may still override it. Physical-card initialization requires separate validation on an authorized test card.
- `keycardRegistryChecks`: State machines for self-flashed Keycard identity (actual FFI, scripted card, and OpenSSL handshake), PIN/PUK setup, and wallet setup (test doubles). For pinned vector sources see [`test-vectors/keycard/`](../../../../test-vectors/keycard/README.md#self-flashed-identity-write-vectors).

## 4. Targeted screens, lifecycle, and interaction

### Startup notice

```sh
adb shell am instrument -w -e suite startupui "$RUNNER"
```

First satisfy device offline prerequisites. Check only centered startup title, primary button above exit, reading gate, information-screen return, and confirmation; do not enter mnemonic, physical-card, or transaction flows. Cover scroll-to-unlock on small screens/large fonts and direct confirmation at sizes where content fits; check process exit separately.

Use the `noticeprefs` suite for notice preferences with scenarios `unconfirmed`, `outdated`, `confirmed`, and `newer`; `failure` simulates save failure in Debug for a UI check. It changes only `startup_notice_revision` in onboarding and does not clear camera onboarding records. `startupui` removes this confirmation key to check first reading and saving; use external UI checks separately for confirmed cold start, in-place upgrade, screen-off, and internal return from initialization.

### Wallet, review, and PIN

| Suite | Coverage |
| --- | --- |
| `walletdetailui` | Workbench and details: address QR, pagination, export switching, wallet row height, swipe left to confirm rename or removal, home view switching, centered top bar and drawer return; compare local pixels while pressing change and export-format switches. |
| `review`, `cardaccountselection`, `signing` | Public amount and change vectors, output indexes, address drawer, rejection prompts, card-type PIN lengths and backspace; PIN/PUK keys remain fixed during one input, clearing and backspace do not rearrange them, and a new input step reshuffles them. Add `-e capture_ui true` for progress, abandon confirmation, and QR layout fixtures; a dedicated installation without camera permission may add `-e scan_permissions true` to check settings navigation and rescan after permanent denial. |
| `cardinitpin` | `start_case=0` checks two entries on initial scripted-card PIN setup, setup confirmation, exit confirmation drawer, and system-back cancellation; `start_case=1` checks one entry with an existing PIN, verification confirmation, and tap prompt. |
| `focused160` (`-e scenario words|review|card`) | `words`: switch 12/24-word built-in keyboard import, edit a single cell after checksum failure, and edit a newly created 24-word `REENTER` in place and submit with “Continue”; `review`: scroll gate, ineffective tap, short-swipe rebound, and full-swipe authorization; `card`: PIN-management identification preparation without tapping a card. |

PIN clearing and resumption after partial signature verification, gate loss, and late in-flight callbacks are verified by JVM and Satochip simulator. Targeted JVM regressions for card tool contracts are `cardInitChecks`, `cardResetChecks`, `cardPinManageChecks`, `keycardManageChecks`, `keycardRegistryChecks`, `cardIdentityChecks`, and `cardCopyChecks`. These do not validate real system authentication, hardware Keystore, or targeted Release behavior.

**Profile persistence** (hardware Keystore): On a blank dedicated Debug test installation, pass `phase` in the following order, using a new app process for every invocation:

```sh
adb shell am instrument -w -e suite walletpersistenceu3 -e phase <phase> "$RUNNER"
```

1. `save`: Enter the naming screen through the public enrollment handoff fixture, save pending-configuration multisig through the UI, and record the returned profile ID and color slot.
2. `complete` and `verify`: Additionally pass `-e profile_id <ID> -e color_slot <slot>`. `complete` enters scanning from the same profile; present a QR code of account 0's native P2WSH `policy` text from `test-vectors/psbt/multisig-core.json`, scroll to review, and confirm. `verify` cold-starts to check descriptor, ID, and color slot and opens read-only multisig configuration.
3. `sort` and `verify-sort`: Add a second public profile on the same network, perform targeted stacked-card and list drag operations, then cold-start and check order and view preference. Both test profiles remain in that test installation.

### Profile storage and system authentication

Check authentication, cancellation, and relocking separately with an empty list and existing wallets; verify rename and order persist after restart. Isolated profile tests cannot determine whether the real list is empty. Wallet profiles support V2 only; run `walletProfileRegistryChecks` to verify both app-lock modes and interoperability with pinned samples.

**Isolated emulator limitations.** On API 37, `profileStorage` reported software keys and `walletpersistenceu3 save` did not observe the profile write. Another blank installation used a corrupted test profile: startup displayed read failure and requested second confirmation to clear; after confirmation it still returned to the error screen. This environment validated only error and confirmation UI. Do not induce corruption in an installation with user data.

**App lock and phone lock.** On a dedicated offline device, enable the app's “App lock” using system authentication. Cancel authentication after cold start and verify the locked screen remains and wallets and card tools are inaccessible. Reauthenticate to enter home, turn off the screen, and confirm system lock. Unlock the phone and verify the app requires authentication again before original data can be accessed. Record results separately with no wallet rows on home and with existing wallets. No wallet rows on home does not prove the card list is empty.

**Isolated storage checks.** The following three suites are only for matching Debug product and test APKs. First run in a separate temporary directory without starting an Activity:

```sh
adb -d shell am instrument -w -e suite profileStorage "$RUNNER"
```

`profileStorage` uses temporary Android Keystore keys and simulated authentication to check sorting, reopening after enabling app lock, corrupted authentication tags and ciphertext, unknown versions, tampered protection-mode flags, retention of the original file on rejection, reconstruction, and rewriting. Check AES and HMAC hardware levels and cleanup assertions in the result. Do not use product fixed keys for destructive tests; changing the file directory alone does not isolate keys.

**Real authentication and cross-process readback.** First confirm app lock is enabled and the device owner can cooperate with successive authentication prompts. Use `isolatedAuth` by default. After normal app unlock, it invokes the product profile registry, file storage, and wrapping logic via a separate test adapter, directory, and authentication key; it checks only product wrapping-key attributes and does not write test wallets or cards to app lists.

```sh
adb -d shell am instrument -w -e suite isolatedAuth -e phase create "$RUNNER"
# Enter the fixture_id returned by this create in the next line.
PROFILE_ID='<fixture_id>'
adb -d shell am instrument -w -e suite isolatedAuth -e phase rename -e profile_id "$PROFILE_ID" "$RUNNER"
adb -d shell am instrument -w -e suite isolatedAuth -e phase verify -e profile_id "$PROFILE_ID" "$RUNNER"
```

Each invocation uses a new process. Run them one at a time in order and complete system authentication on the phone. Check `result=PASS`, `INSTRUMENTATION_CODE: -1`, and the same `fixture_id` each time. After rename verify ciphertext changed; finally check the renamed value, account, binding, color slot, and ID, and confirm temporary directory and keys were cleaned up. On an intermediate failure, inspect residual state before repeating; do not blindly recreate.

**Test writing to app lists.** Only on a dedicated test installation authorized to save public fixtures, with both wallet and card lists empty, replace the suite name in the three commands above with `authfixture160` and use the ID returned by that suite. It saves `160-UI-TEST-Signet` and an associated simulated-card record; after rename it retains `160-UI-TEST-Renamed` and the card record. If either list is nonempty, creation must reject before writing without clearing existing data. Separately use normal UI to check list display, no repeated authentication for foreground management, and relocking with data present. Sorting and multisig configuration have separate `walletpersistenceu3` prerequisites above.

### Lifecycle and cross-process return

When offline conditions fail, verify the signing session ends immediately and the original transaction cannot resume after offline state is restored.

Use `--phase 3` for `sign-cancel`, `sign-background`, `sign-recreate`, `kill`, and `offline-loss`. The last is allowed only on a disposable emulator explicitly selected with `OMS_ADB_SERIAL`. Enable Airplane mode and disable Wi-Fi and Bluetooth first. After the first signature passes verification, the script disables Airplane mode, checks the session exits on its own, restores Airplane mode, and checks cold start. Force-stop cannot substitute for this assertion.

Use `recents` for scanning, signing PIN input, and mnemonic display cases (1, 6, 7), judging session behavior only. For Debug and internal Release Test, also run `backup_rejection` with `python3 ci/check-host-process.py camera`; send synthetic numeric frames to the public scan parser and check the error prompt, accessibility tree, absence of transaction review, and rescan recovery. This check starts after frame capture.

Use `python3 ci/check-product-lifecycle.py --phase <phase> --operation <event>` for targeted lifecycle checks; select the device with `OMS_ADB_SERIAL` (requires an authorized device with matching product and test APKs installed; it manipulates foreground/background state and stops the app after each case). Judge ordinary focus loss under [02 section 4.5](../../02-threat-model.md#45-focus-loss-screen-off-and-session-termination): for B/C, confirm the original `:session` PID and corresponding secure state remain, then actively terminate and verify cold start. Activity recreation destroys the original session Activity; the test verifies its process exits. Explicit termination and force-stop are verified separately.

- Select the entry with `--phase`. 0, 5, and 7 enter from card initialization; 1–4 from a public wallet profile; 6 checks clearing input on backgrounding from the signing PIN screen and return to the original transaction. `--phase 0 --operation card-pending` checks Activity recreation after PIN submission while waiting for a card; `--phase 7 --operation screen-off` checks screen-off exits the old process during mnemonic display. The main process checks the empty-home entry.
- Cancellation, backgrounding, and force-stop during signing use the same 0.16 simulated card as scripted-card export; prepare its classpath first. The first input signature must already be verified before backgrounding; afterwards the app closes the card channel and retains that signature.
- Camera permission cases check denial, opening system settings, and returning to rescan after granting on “Scan transaction”; a separate initialization session then verifies blocking external navigation and cleanup during mnemonic input. Record physical screen-off and camera resource results separately by device and event.
- The `handoffbinder` suite checks public Binder verification information and one-time handoff.

Do not judge cross-process return using instrumentation resident in the process under test: Android stops other same-package processes after the test process exits. Use the following entry points; both operate public UI and send no physical-card commands:

- `python3 ci/check-initialization-return.py`: After initialization aborts, `:session` PID exits, main process remains, returns to “Card tools,” reenters “Initialize card” and exits, finally returning to home “My wallets.”
- `python3 ci/check-session-handoff.py --serial <device-serial>`: From production entry points, check that ordinary navigation away from initialization and reset identification screens retains the old process, and explicit exit returns to the main process; the device needs available NFC. Debug builds may add `--kill-session` to check abnormal session-process exit.

## 5. UI language

Run the following from the repository root; the full entry point also runs resource checks, positive and negative cases, and `languageChecks`.

```sh
python3 ci/check-localization.py
python3 ci/test-localization.py
python3 ci/test-android-test-language.py
"$OMS_GRADLE" -p app-android --offline --console=plain languageChecks lifecycleChecks accountChecks walletProfileRegistryChecks sessionChecks cardCopyChecks reviewChecks processDebugResources compileDebugAndroidTestKotlin
```

- Resource checks compare keys, types, format parameters, and plural `other` between default English and registered languages and scan hard-coded text. Static matching covers only common visible calls; manually review indirectly passed messages, engine reasons, and dynamic concatenation at each location. A third language is checked only with temporary test resources and does not enter the product package.
- `languageChecks` validates first-preference resolution, explicit save and reread, system-settings doubles, public messages, and plural parameters. Wallet profile checks reopen the same public single-signature and multisig fixtures in another language, comparing profiles, addresses, account export text, and both CBOR payloads.

### Device language matrix

- **Prerequisites**: First run full checks under the [unified entry point](../testing.md#1-unified-pre-commit-entry-point); use isolated API 26–32 and 33+ emulators respectively. Fixtures confirm the pre-use notice on the test installation.
- **Command**: Set first and second system preferences and app preference according to the [language matrix](../android-localization.md#1-language-selection-and-system-fallback-contract), then run; replace `en` with `zh-Hans` when Simplified Chinese is expected.

  ```sh
  adb shell am instrument -w -e suite language -e expected en "$RUNNER"
  ```

- **Check**: Titles actually read by main and new session processes, language selection for the test APK's French-only resources and English fallback for missing items; English titles when the first system language is `es` and the second `zh-CN`; selected setting, manual selection both ways, selecting the current item, cold start, and external system setting and clearing on 33+. Trigger configuration recreation with public fixtures and check A/B/C treatment and window protection under [02](../../02-threat-model.md). Do not collect secret plaintext.
- **Configuration recreation after signing interruption**: First prepare the [Satochip 0.16 simulator](hardware-card-testing.md#full-simulator-and-same-card-comparison), run `python3 ci/check-product-lifecycle.py --phase 3 --operation sign-recreate`, and confirm progress retained, PIN and authorization cleared, old session exited, and cold-start state empty.

### Page language walkthrough

Internal Release Test may check settings, help, security information, and license screens without screenshots. Install product and test packages from the same build, set `LANG_TAG=en` or `zh-Hans`, and run:

```sh
adb shell am instrument -w -e suite settings -e language "$LANG_TAG" "$RUNNER"
adb shell am instrument -w -e suite cardlanguage -e language "$LANG_TAG" "$RUNNER"
```

These entry points do not pass `capture_ui`. Settings interaction assertions do not cover actual screenshot behavior. If missing classes, methods, or fields occur only in internal Release Test, first check the matching APKs and interfaces called by the separate test package in `app-android/proguard-release-test.pro`. Retain the full failure stack and check language restoration on retest.

On an isolated Debug test installation, set `LANG_TAG=en` and `LANG_TAG=zh-Hans` and run the following for each. Ordinary suites default to English when `-e language` is omitted. `cardlanguage` retains the current app language when omitted. `settings` first checks following the system and switching both ways, then checks screens in the specified language. `language` checks only whether the existing language matches the expectation, retaining separate Chinese and English title samples.

Start every run offline with an unconfirmed notice and no real wallets; check at normal width and at 360 dp narrow width with font scale 1.3. Device layout must be accepted against the actual screen.

```sh
adb shell am instrument -w -e suite startupui -e language "$LANG_TAG" "$RUNNER"
adb shell am instrument -w -e suite settings -e capture_ui true -e language "$LANG_TAG" "$RUNNER"
adb shell am instrument -w -e suite walletdetailui -e language "$LANG_TAG" "$RUNNER"
```

1. The notice can be confirmed only after reading to the end; open security information, return, and confirm to enter empty-wallet home; check the add button and card-tool description.
2. In settings check language self-names, security information, user guide, terms and privacy policy, about, certificate fingerprint, and licenses. Full terms and privacy text must be readable offline; check both after switching language, and returning to settings must not require consent again. Long text scrolls and the back button does not cover the title.
3. In wallet list, details, addresses, account export, and management, long addresses, paths, and fingerprints must be fully readable and buttons usable. Also check address match, not found, cross-network, save, and temporary-use prompts.

Card copy (do not tap reset, touch physical cards, take screenshots or record video; this does not replace physical-card acceptance of initialization, credential management, or reset):

```sh
"$OMS_GRADLE" -p app-android --offline --console=plain processDebugResources cardCopyChecks cardErrorChecks cardInitChecks cardPinManageChecks cardResetChecks keycardManageChecks keycardRegistryChecks cardIdentityChecks pinChecks inputChecks compileDebugAndroidTestKotlin
adb shell am instrument -w -e suite cardlanguage -e language "$LANG_TAG" "$RUNNER"
```

Run the bilingual, narrow-screen, and enlarged-font combinations above. On confirmation screens expand “View card identity information” and check Satochip 0.12 identity public key and trust explanation, synthetic fingerprint verification during recovery, interrupted new PIN write, and Keycard reset confirmation: warnings scroll fully, fingerprints are complete, and actions reachable. Reset is disabled both before checking backup confirmation and after unchecking it.

Scanning and transactions (screenshots only for public fixtures):

```sh
"$OMS_GRADLE" -p app-android --offline --console=plain processDebugResources cameraChecks qrChecks reviewChecks signingChecks accountChecks sessionChecks compileDebugAndroidTestKotlin
adb shell am instrument -w -e suite review -e capture_ui true -e language "$LANG_TAG" "$RUNNER"
adb shell am instrument -w -e suite signing -e start_case 0 -e capture_ui true -e language "$LANG_TAG" "$RUNNER"
adb shell am instrument -w -e suite signing -e start_case 1 -e capture_ui true -e language "$LANG_TAG" "$RUNNER"
```

- Payment, verified change, fee warnings, timelocks, final address characters, rejection reasons, and long English warnings on review must be fully readable; slider gate behavior must match in both languages.
- On signing progress, interruption, and export screens, check abandon confirmation, cancel, return, QR density and speed, remaining signature count, same-card resumption prompts, and button reachability. Separately add `-e scan_permissions true` on an isolated installation without permission to check scanning permission.

## 6. Screen capture protection

For targeted overlay protection on Android 12 and later, check main entry and separate session windows individually to confirm system window state enables hiding non-system overlays. With a dedicated test device and controlled non-system overlay, check it hides on entering the app and returns on leaving, and check system authentication, camera permission, and review operations. When only window flags are checked, record that separately; do not claim actual overlay testing passed. On Android 8–11 verify the app still starts and enters a session.

The screenshot policy is governed by [02 section 4.6](../../02-threat-model.md#46-screenshots-and-recent-task-previews); check Release windows screen by screen under that section. Window checks verify both policies according to the debuggable flag; Release package checks must reject debuggable, without adding a product runtime switch.

- **When**: Changes affect secret plaintext screens, window protection, or screen transitions.
- **Commands**: For targeted Release checks use `python3 ci/check-host-process.py` with `cardinit 0`, `cardinit 1`, `keycardcredentials`, and `singlesig 0`, covering generation, import, credentials, and transactions respectively. Run home and card tools separately with `adb shell am instrument -w -e suite host -e mode navigation "$RUNNER"`. Use system screenshots to verify ordinary screens can be captured and protected screens are obscured; record OS version and rendering method.
- **Coverage**: Entering secret screens, frame-commit boundary when returning from a secret to an ordinary screen, fallback retaining protection until close on Android 8/9 or software-rendered windows, and ordinary screen entry into recent-task preview.
- **Screenshot convention**: Existing suites may add `-e capture_ui true`; screenshots are written to the test package's `externalCacheDir/ui-snapshots` and used only for public vectors, synthetic secrets, and blank/public-state screens. Never capture real mnemonics, passphrases, PUKs, or backups. The cache may be deleted after retrieval.
- **Cannot prove**: State fixtures and public backup doubles support visual comparison only; they are not evidence of physical-card success or random generation.
