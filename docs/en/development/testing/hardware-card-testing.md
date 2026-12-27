<!-- source-sha256: 2f5ed91b83b90086b87dc0c45e971cfba56969e8f8090c65cebc6a2e17f7f91c -->

# Hardware card testing

> **Audience**: Contributors and agents testing Satochip, Keycard, scripted card responses, or QR transfers between physical devices.

Use this guide to test physical cards on a desktop, scan QR codes between devices, check both supported Satochip versions, and verify Keycard against pinned sources. It also covers tests specific to each card family. Start with the [testing guide](../testing.md). For tests on Android, see [Android device testing](android-device-testing.md). Evidence boundaries for software vectors, scripted cards, and simulators are in [main guide section 4](../testing.md#4-records-and-judgments).

Physical-card operations require the project maintainer's explicit authorization for the target card and specific operations. Initialization, erasure, PIN guessing, and exhausting retry counts are not routine verification; environment-variable switches for tests prevent accidental activation and do not replace authorization.

**Reproducing these tests**: The full software vectors and Satochip 0.12 / 0.16 simulators can be run without a physical card (see risk level 0 below). Contributors with their own blank or test Java Card, Satochip, or Keycard containing no real funds may reproduce the commands at the applicable risk level. Compatibility reports should identify phone OS version, card source, Applet version, and cases actually tested.

## Index by operation risk

Before running commands, confirm the risk level and authorization scope, then use the relevant card-family section:

| Risk level | Card contact / side effects | Coverage entry |
| --- | --- | --- |
| 0. Zero risk (no physical card) | No real card contact or state change | Satochip: [protocol regression](#protocol-profile-and-signing-regression), [entropy mixing](#entropy-mixing-regression), [full simulator](#full-simulator-and-same-card-comparison); Keycard: [pinned sources and offline positive/negative cases](#3-keycard-pinned-source-entries), [SELECT vectors](#select-vectors), [card entropy](#card-entropy), [wallet setup vectors](#wallet-setup), [BIP86 vectors](#bip86-schnorr-signing) |
| 1. Read-only identification (no PIN) | Contacts reader and card; no PIN, writes, or attempts consumed | Satochip: `ci/inspect-satochip-status.java` ([reference tool regression](#reference-tool-regression)); Keycard: [v2 vectors and PC/SC read-only probe](#v2-vectors-and-pcsc-read-only-probe) |
| 2. Authorized account reading and signing | Consumes PIN verification on an authorized test card (never guess/retry); no seed writing or erasure | Satochip: [desktop physical Satochip](#desktop-physical-satochip); Keycard: [authorization and account reading](#authorization-and-account-reading), [Keycard signing and independent verification](#keycard-signing-and-independent-verification) (always supply `--out`; mind `--case` scope) |
| 3. Initialization, card writing, and factory reset | **Changes card state and irreversibly clears the card wallet and PIN**; requires separate explicit authorization | Satochip: [desktop initialization and reset](#desktop-initialization-and-reset), [same-card comparison (physical card)](#full-simulator-and-same-card-comparison); Keycard: Android `CARD_RESET` / `KEYCARD_MANAGE` targeted acceptance |
| 4. End-to-end QR scanning on a phone | Physical device + physical card + watch-only wallet; record separately for each candidate package | [Physical optical](#physical-optical-tests), [BIP86 acceptance build and retest entry](#bip86-acceptance-build-and-retest-entry) |

## 1. Physical cards and optical tests

See [Test Results and Coverage](evidence.md#4-desktop-physical-cards-and-independent-verification) for desktop and phone test scope. With simulated cards, separately check first tap, card substitution, identity before writing, enrollment result, and failed resumption paths; see [phone NFC identity checks](evidence.md#phone-nfc-identity-checks) for interpretation.

Review entries are `cardIdentityChecks` (set both `OMS_SATOCHIP_SIM_CLASSPATH` and `OMS_SATOCHIP_SIM_V012_CLASSPATH` and verify both versions actually run) and `cargo test --locked -p oms-signer-satochip --lib seed_import_to_substituted_satochip_is_rejected_before_pin_or_seed`. Ordinary JVM regression without simulator environment variables cannot alone prove coverage of both versions.

### Desktop physical Satochip

- **When**: Changes affect the desktop physical Satochip path and the project maintainer has authorized a dedicated test card.
- **Command**: Run `#[ignore]` cases in `crates/oms-cli/tests/satochip_hardware.rs` by exact name; do not use global `--ignored` to trigger PIN operations in bulk. For example:

  ```bash
  cargo test --locked -p oms-cli --test satochip_hardware \
    satochip_fresh_channels_account_and_digest_signature -- --ignored --exact
  ```

  `ci/satochip-regtest-e2e.py` is the manual physical-card CLI and Bitcoin Core independent verification entry point. Defaults are 0.12 and P2WPKH. Use `--card-file` for a separate local Markdown test profile with the fields below; do not pass the BIP84 public JSON profile. With `--profile 0.16`, specify a separate profile; never reuse the default 0.12 profile. Add `--account-type p2tr` to check BIP86. Python checks file metadata only; Rust reads credentials from the same profile. Do not edit or replace it during execution.
- **Prerequisites**: The same initialized, authorized dedicated test card with no real funds; quit Sparrow and other programs using PC/SC; prepare credentials as below. `satochip_pysatochip_independent_judge` additionally needs the external Python runtime pinned by `sources.json`.
- **Does not prove**: Phone NFC, scanning, or optical round trips.

| Preparation | Convention |
| --- | --- |
| Local file | `docs/local/stage4-test-card.md`, in a Git-ignored directory; restrict to owner read/write (0600) |
| PIN | Field `PIN`, with the value in backticks after an English or Chinese colon; 4–16 ASCII digits. Use only a known correct PIN; do not guess or automatically retry |
| Trusted card identity | Field `测试卡 Authentikey（仅本地测试，负责人授权首次引导）`, value in backticks as a 33-byte compressed public key in hex; must have an independent trusted source |
| Wallet reference | Fields `Sparrow 主密钥指纹` and `Sparrow BIP84 account tpub`, values also in backticks; obtain from the Sparrow watch-only wallet for this card, account path `m/84h/1h/0h` |
| Independent tool | Pinned by the relevant `sources.json`: pysatochip v0.12.6 for 0.12 and v0.18.5 for 0.16. `ci/satochip-reference.py` checks the source with `--profile 0.12` or `--profile 0.16` and `--check-runtime`; see [Satochip vector notes](../../../../test-vectors/satochip/README.md#016-profile) |

Do not put credential values in documentation, issues, command arguments, environment variables, or logs, or read local credentials to generate PR content. Field format and reading logic are governed by `satochip_hardware.rs`. Card identity public keys and wallet master fingerprints are not interchangeable; do not automatically run bootstrap cases. The PIN is delivered only from Rust clearable buffers through a private pipe or a PTY with echo disabled. The independent Python verifier briefly handles the PIN; no claim is made that all upstream copies are erased.

### Physical optical tests

Using the candidate package and public fixtures, verify phone scanning, QR return, card tapping/removal, and power behavior on a physical device. Record physical evidence separately for each candidate; page tests verify software state only. When the project maintainer decides to publish, follow the [release regression rules](release-testing.md#3-regression-by-change-and-evidence-reuse).

## 2. Satochip dual-version acceptance entries

`sh ci/fetch-satochip-upstream.sh` fetches pinned source into `build/upstream-src/` (overridable by `OMS_UPSTREAM_SRC_DIR`) and checks commit, paths, and digests against the profile manifests. The ignored cache is not part of `check-all`. 0.16 selects its cache via the manifest's `cache_subdir`; 0.12 requires caller-supplied `PYTHONPATH` pointing to root `sources.json` commit `05829eb`, not a same-named directory from another tag. Neither profile falls back to or substitutes for the other.

If the script is unavailable, obtain the same pinned source manually and verify each digest against `sources.json`:

```sh
repo=/path/to/PigeonSigner
dir=${OMS_UPSTREAM_SRC_DIR:-$repo/build/upstream-src}
mkdir -p "$dir"
git clone --quiet https://github.com/Toporin/SatochipApplet.git "$dir/SatochipApplet-048d789"
git -C "$dir/SatochipApplet-048d789" checkout --quiet --detach 048d789af6581d0391a1581358f28db0c4915230
git clone --quiet https://github.com/Toporin/pysatochip.git "$dir/pysatochip-49d1100"
git -C "$dir/pysatochip-49d1100" checkout --quiet --detach 49d1100054f010baae952fe1f0c1104958c0a07b
(cd "$dir/SatochipApplet-048d789" && shasum -a 256 CHANGELOG.md src/main/java/org/satochip/applet/*.java src/test/java/org/satochip/applet/SatochipTest.java)
(cd "$dir/pysatochip-49d1100" && shasum -a 256 pysatochip/CardConnector.py pysatochip/SecureChannel.py pysatochip/JCconstants.py pysatochip/CardDataParser.py)
```

| Command | Coverage |
| --- | --- |
| `python3 test-vectors/satochip/v0.16/generate-v016-vectors.py [directory]` | Regenerate 0.16 protocol, signing, initialization, and reset vectors after checking cached digests |
| `python3 test-vectors/bip/generate-card-entropy-mix.py [file]` | Regenerate entropy-mixing vectors; requires Node and pinned python-mnemonic / Coleman tools |
| `sh ci/satochip-sim/build-v016.sh check` | Install the 0.16 Applet on pinned jCardSim for minimal runtime checks (SELECT, handshake, wrapped commands, `GET_RANDOM`, `0xFD`); without arguments, build only |

### Protocol profile and signing regression

- `cargo test --locked -p oms-signer-satochip`: Runs 0.12 regression and `tests_v016.rs`. The latter replays status, identification, handshake, account, and signing vectors; checks decrypted request contents, MAC, and counters against OpenSSL / pysatochip expectations; and covers profile mismatch rejected before PIN, first-identity cross-check, PIN re-verification on resumption, high-S normalization, and fail-closed behavior. `profile.rs` separately checks positive and negative read-only identification (0.12 needs SELECT plus GET STATUS, 0.16 only SELECT).
- First-tap 0.12 identity recovery: `v012-identity-recovery.json` covers two handshakes yielding a unique identity, replay of one response, and card substitution between handshakes, failing closed without PIN. Rust and Android `cardIdentityChecks` share this vector. With `OMS_SATOCHIP_SIM_V012_CLASSPATH` set, `cardIdentityChecks` also tests first-tap account reading on the pinned real 0.12 Applet and no PIN on card substitution. Simulator results do not replace physical-card acceptance.
- FFI `cross_family_probe_tests`: Check that channels close after every identification and rejection.
- `cargo run -p oms-cli -- satochip-identify --simulator 0.12|0.16`: With the appropriate classpath, output `protocol`, `applet`, and `model` on the simulator; read-only, no PIN.

### Factory reset regression

- `cargo test --locked -p oms-signer-satochip factory_reset_tests`: Replay 0.16 identification, identity checks, encrypted reset, and same-tap readback vectors, checking abnormal responses, identity mismatch, card removal, and cancellation. Also run 0.12 five-round and read-only confirmation tests, and `new_auto()` automatic profile selection on first `inspect` with no profile for an unknown Applet.
- `cargo test --locked -p oms-ffi --lib factory_reset_tests`: FFI tag-based swap prevention, profile and total steps; under automatic selection, `model` is empty before identification and includes total steps afterward.

### Initialization backend regression

- `cargo test --locked -p oms-signer-satochip initialization`: Replay 0.12 (including positive and negative `0x9A` `CHALLENGE_RESPONSE_PKI`) and `v0.16/init-vectors.json` (`0x30` `GET_RANDOM`), covering card entropy, disabled policy and unavailable fallback, PIN lifetime across failures, original-card retry, unknown SETUP outcome, no retries after completion, and cancellation races. Retry channel doubles only rewrap externally pinned plaintext with the appropriate counter; expected results are not generated by product code.
- `cargo test --locked -p oms-signer-satochip secret::card_random_tests`: Redaction, one-shot byte transfer, and Drop erasure.

### Entropy mixing regression

- `cargo test --locked -p oms-card-provisioning`: Replay `card-entropy-mix.json`, checking entropy, 24 word indices, seed, and Coleman Signet account case by case; cover fail-closed phone RNG, old-word clearing, secret-type redaction and erasure. Does not prove card RNG quality.
- `python3 ci/test-source-guards.py`: Positive and negative source guards for RNG, domain labels, secret construction, and secret-type derivation rules.

### FFI, CLI, and Android regression

- `cargo test --locked -p oms-ffi --lib entropy_tests`: Fixed modes, repeated consumption of one handle, discard/consume/cancel races, late results, RNG failure, and cleanup after completion.
- `cargo test --locked -p oms-cli`: Arguments and default 0.12 path.
- Android JVM: `cardInitChecks`, `cardResetChecks`, and `cardErrorChecks` cover unified initialization (shared card entropy for both versions, explicit fallback, retry, deferred profile selection, and rejection of another version), reset page state, and errors. `cardIdentityChecks` covers the entry-process Satochip identification page (cannot continue before identification, successful version lock, discard expired taps, manual version page only on failure). Mnemonic semantic checks reject secret words such as `card` and `setup` in text or descriptions. Both Debug and Release must actually run; compiling the test APK is not a substitute.
- Device gate: `cardinit` and `cardreset` suites are in [Android Device Acceptance section 3](android-device-testing.md#3-card-flows-and-session-process-suites); the `card` suite checks that real FFI sends no PIN on version mismatch.

JVM checks connected to simulated cards require explicit classpaths and skip if unset:

- Set `OMS_SATOCHIP_SIM_CLASSPATH` to the contents of `classpath-v016.txt` and run `cardInitChecks`: the Android state machine connects through real FFI to an in-memory 0.16 simulated card, covering single-session initialization, mixed generation and regeneration, one reset, disabled card randomness, communication interruption, and PIN re-entry after non-communication failure. Under the same variable, `cardIdentityChecks` uses public review fixtures for cancellation and signing during account switching, and checks that UI session PIN state matches Rust `has_card_session_pin()` after tap failure (retained on card removal, cleared on abnormal card state, absent after session end).
- Also set `OMS_SATOCHIP_SIM_V012_CLASSPATH` to the contents of `classpath.txt`; `cardIdentityChecks` additionally covers blank-card enrollment from the wallet workbench: first-tap identification for both versions, readback after initialization, and no default-wallet handoff after secret-session cleanup.

### Desktop initialization and reset

Desktop `account` / `sign --card` and `card-init` accept `--card-profile 0.12|0.16`, defaulting to 0.12. `card-init` imports an existing backup by default; `--words 12|24` selects import length. `--generate` displays a new backup and requires complete re-entry; both versions use exactly 24 words and reject explicit `--words`. Card randomness may be explicitly retried only on retrieval failure. If unavailable or retry is abandoned, type `phone` to confirm phone fallback. Secret input must come from an interactive terminal; avoid screen recording and logs during generation.

`card-reset` is a desktop development entry for 0.16 only: after identification type `erase` to confirm, then present the card again for one reset and same-tap readback. On unknown outcome only explicit `check` can read status; it does not resend. PC/SC has no NFC tag identifier, so the CLI reuses the backend-locked Authentikey to check the same card and must not fabricate a tag for FFI. Use Android for 0.12's five-round flow. PC/SC lacks `set_timeout`; the reset session returns `Transport` before identification under 04 section 2. Do not record simulator success as PC/SC physical-card reset success.

After generating classpaths with `ci/satochip-sim/build.sh` / `build-v016.sh`, run simulator cases (use the corresponding directory when `OMS_SATOCHIP_SIM_DIR` is set):

```bash
OMS_SATOCHIP_SIM_CLASSPATH="$(cat /tmp/pigeon-satochip-sim/classpath.txt)" \
  cargo test --locked -p oms-cli --bin oms-cli simulator_ -- --ignored --skip simulator_v016_
OMS_SATOCHIP_SIM_CLASSPATH="$(cat /tmp/pigeon-satochip-sim/classpath-v016.txt)" \
  cargo test --locked -p oms-cli --bin oms-cli simulator_v016_ -- --ignored
```

0.16 cases cover initialization import, mixed generation, FFI authorization and reauthorization, PIN retry, explicit fallback, import cleanup, late response after cancellation, one FFI reset, and desktop read-only confirmation of an unknown result.

### Reference tool regression

`ci/satochip-reference.py` checks the profile manifest before importing the reference library or touching a card; see [Satochip vector notes](../../../../test-vectors/satochip/README.md#016-profile). `ci/inspect-satochip-status.java` identifies 12/18-byte status by SELECT shape and displays policy read-only; `--check-status SELECT_HEX STATUS_HEX` replays offline.

```bash
PYTHONPATH=/path/to/pinned-pysatochip-05829eb \
  python3 ci/test-satochip-tools.py
```

Tool regression requires matching reference source for both versions and the JDK specified by `ci/toolchain.json`. It checks profile selection, rejection of digest tampering, one explicit PIN, no resend on channel loss, and positive/negative status vectors. A read-only probe reporting 2FA/NFC disabled does not authorize signing or a contactless session.

### Full simulator and same-card comparison

**Full simulator**

- **When**: Changes affect Satochip protocol, initialization, signing, or reset and joint testing of both simulators is needed.
- **Command**:

  ```bash
  PYTHONPATH="$PWD/build/upstream-src/pysatochip-05829eb" \
  OMS_REFERENCE_PYTHON=/path/to/reference-venv/bin/python \
    sh ci/test-satochip-sim.sh
  ```

  The script checks both source digests, builds both simulators, and runs all ignored simulator cases. Python independently verifies signatures for three paths and rejects altered digests. 0.16 also covers two-stage initialization, GET_RANDOM, account, signing, and one reset.
- **Prerequisite**: Reference Python environment outside product dependencies, providing `ecdsa`.
- **Does not prove**: Physical-card behavior.

**Side effects**: The command below **initializes an authorized blank 0.16 test card, writes a public test seed, signs, and requires reset afterward**. Never run it on a card containing real funds or in an unknown state.

**Same-card comparison (physical card)**

- **When**: A same-card comparison between a physical 0.16 card and pinned pysatochip is needed, and the project maintainer has authorized initialization, writing a public test seed, and reset afterward on the target card without funds.
- **Command**:

  ```bash
  OMS_P8_PHYSICAL_CARD=initialize-public-fixture-and-reset \
  OMS_REFERENCE_PYTHON=/path/to/reference-venv/bin/python \
    cargo test --locked -p oms-cli --bin oms-cli \
    physical_v016_p8_public_fixture_and_reset -- --ignored --nocapture
  ```

  The test initializes via production FFI and signs via the backend, checking the Coleman account, pinned pysatochip fingerprint, xpub, public keys and chain codes on three paths, and both parties' signatures. Public output may be archived. The reference tool establishes the channel before explicit PIN submission, sends the PIN at most once, and does not retry after channel loss.
- **Prerequisites**: A single ACR39U and blank 0.16 card; reference environment additionally has pinned pysatochip 0.18.5 requirements (including pyscard and cryptography). The case reads no wallet or PIN from `docs/local`; the public test wallet uses a fixed test PIN and must never hold funds.
- **Does not prove**: Phone NFC or PSBT/Sparrow/Core interoperability.

Post-test cleanup calls `ci/satochip-reference.py --profile 0.16 --reset-public-test-card` with the same authorization variable, the sole ACR39U, and this run's Rust-recorded Authentikey as a positional argument. It first checks the handshake and card identity, sends reset once without restoring or resending the channel, and reads back blank status. If this run did not obtain card identity, refuse automatic cleanup and manually check card state first. On unknown outcome perform only a read-only check; do not rerun the test or cleanup command. This cleanup does not count as passing the product PC/SC reset entry.

## 3. Keycard pinned-source entries

`sh ci/fetch-keycard-upstream.sh` fetches four pinned commits to `build/upstream-src/keycard/` and checks their sources; see [Keycard source notes](../../../../test-vectors/keycard/README.md#fetching-and-verification). The ignored cache is not part of `check-all` or the product dependency graph. Normal `check-all.sh` execution runs offline positive and negative cases without network or cache:

```bash
python3 ci/test-keycard-fixture-sources.py
```

The `test-vectors/keycard/generate-*.py` generators below all require the pinned cache and are not in `check-all`; source facts asserted during generation are in the corresponding sections of the Keycard source notes. The vectors themselves run in normal workspace tests.

### SELECT vectors

The generator is `generate-select-vectors.py`. `cargo test -p oms-signer-keycard` executes `select-vectors.json` case by case: positive cases must identify as declared and negative cases must reject as declared. See [Keycard source notes](../../../../test-vectors/keycard/README.md#select-vectors) for signing.

### v2 vectors and PC/SC read-only probe

When changes affect only desktop identification, handshake, encrypted responses, and fail-closed behavior, normal workspace tests run the [pinned v2 vectors](../../../../test-vectors/keycard/README.md#v2-vectors). For a physical-card probe first read the certificate using the pinned official CLI `keycard --test-card --json info`, confirm there is no `certificate_verification_error`, then run against the same authorized test card:

```bash
cargo run --locked -p oms-cli -- keycard-probe --reader "ACS ACR39U ICC Reader"
cargo test --locked -p oms-cli --bin oms-cli keycard_probe::tests::keycard_read_only_hardware_probe -- --ignored --exact --nocapture
```

Compare the certificate, identity public key, test CA classification, and v2 handshake result. Record card model, reader, actual Applet source, and commands run. If the reader or test card is unavailable, leave the case pending.

### Authorization and account reading

Command shapes are pinned in [`account-vectors.json`](../../../../test-vectors/keycard/account-vectors.json) (generator `generate-account-vectors.py`); account fields follow the [official BIP32 test vectors](../../../../test-vectors/bip/bip32.json). Normal workspace tests use scripted cards to cover zero PIN for untrusted cards and bad handshakes, one PIN submission, remaining attempts on wrong PIN, no resend after post-PIN timeout, channel closure on failure, account fields matching vectors, and never sending private-key export or master-chain-code commands.

Before physical-card account comparison, set `KEYCARD_IDENTITY` to the target card's independently verified complete compressed identity public key (66 hex digits). Enter the device/card owner's test-card PIN only at the hidden prompt.

```bash
cargo run --locked -p oms-cli -- keycard-account --reader "ACS ACR39U ICC Reader" \
  --trusted-card "${KEYCARD_IDENTITY:?set KEYCARD_IDENTITY}" --path m/84h/1h/0h --network signet
```

Compare master fingerprint, parent fingerprint, account public key, chain code, and xpub individually against the pinned official CLI on the same card and path; any mismatch fails. Enter PIN only hidden in an interactive terminal, never in command lines or files. Desktop Keycard account and signing commands require the complete identity public key via `--trusted-card`; `--production-ca` is only for read-only probe classification.

### Keycard signing and independent verification

Run only cases explicitly authorized by the project maintainer on a dedicated test card without funds. Prepare an initialized card, PC/SC reader, pinned Bitcoin Core and Sparrow, and quit programs using the reader. The script reads target identity public key and test PIN from local `docs/local/keycard-test-card.md` and answers hidden prompts through a PTY. If credentials are missing, identity uncertain, or PIN unknown, leave pending; do not guess or automatically retry.

Create a separate `--out` directory with `mktemp` for each run, retaining that run's `summary.json`, per-case results, and PSBTs. The example runs only authorized P2WPKH single-signature; replace `--case` with a value from the table for other scenarios.

```bash
mkdir -p build/reports &&
out=$(mktemp -d build/reports/keycard-regtest.XXXXXX) &&
python3 ci/keycard-regtest-e2e.py --out "$out" --case p2wpkh
```

| Scenario | Individual case options |
| --- | --- |
| ECDSA single-signature | `p2pkh`, `p2sh-p2wpkh`, `p2wpkh` |
| BIP86 single-signature | `p2tr` |
| Simulated interrupted signing resumption | `p2wpkh-resume`, `p2tr-resume` |
| Native P2WSH 2-of-2 multisig | `p2wsh-multisig` |

**Batch and full authorization**: Repeat `--case` for multiple authorized cases. Omitting `--case` runs all seven cases in the table and is permitted only when the project maintainer explicitly authorizes every scenario for that card. The script does not automatically filter by authorization scope.

The script starts offline regtest (`-networkactive=0`), reads the card account and imports a read-only descriptor, constructs a spend, signs with `oms-cli sign --keycard`, and submits it to Core `finalizepsbt` and `testmempoolaccept`. Single-signature and resumption also use headless Sparrow (`ci/sparrow-single-sig`) as an independent signature verifier and require `isSigned`. Multisig uses the card for one half and an integration test seed as an independent cosigner for the other.

Resumption cases pass `--drop-after 1 --resume` to the CLI, simulating card removal after the first signature, re-identifying and checking locked identity in the same process, re-entering PIN, and signing only unfinished inputs. Record this only as simulated interruption. Physical card removal, substitution, NFC, phone optical round trip, Sparrow GUI finalization, and physical 4.0.1 cards require separate evidence. For manual resumption, return the same card and press Enter when prompted.

### Card entropy

Vectors: [`challenge-vectors.json`](../../../../test-vectors/keycard/challenge-vectors.json) (generator `generate-challenge-vectors.py`). Normal workspace tests require a scripted card to return 32 bytes in this shape; length mismatch and status rejection produce no entropy handle, and entropy retrieval sends no PIN. The mixed 24 words match [`card-entropy-mix.json`](../../../../test-vectors/bip/card-entropy-mix.json) byte for byte. Android JVM checks cover tap order, retapping on failure, and the 24-word constraint.

### Wallet setup

Vectors: [`wallet-vectors.json`](../../../../test-vectors/keycard/wallet-vectors.json) (generator `generate-wallet-vectors.py`; Python `hashlib` independently computes the BIP39 seed, and accounts come from official BIP84 vectors). Normal workspace tests require the account derived from this seed by the bitcoin library to match the vector and use a scripted card to cover one `LOAD KEY`, zero `LOAD KEY` for an already loaded wallet or wrong card, no retry on readback mismatch, only new-connection read-only verification after card removal with unknown outcome, no seed sent when canceled before transmission, and seed and `Debug` erasure. `cargo test -p oms-ffi keycard_wallet_tests` also checks FFI one-shot state, PIN re-entry, verification, and cleanup.

### BIP86 Schnorr signing

Vectors: [`schnorr-vectors.json`](../../../../test-vectors/keycard/schnorr-vectors.json) (generator `generate-schnorr-vectors.py`, expectations from official BIP86 and BIP341 vectors). Normal workspace tests require the derived internal key to match the first BIP86 address, no-script-tree TapTweak to produce the official output key, and secp256k1 verification of the official BIP341 signature. Scripted cards cover one `SIGN`, odd/even internal public keys, command binding to sighash, tweak and path, no command on planned output-key mismatch, and no progress for a wrong returned internal key, bad signature, or card rejection. `cargo test -p oms-ffi` also checks Keycard account types include P2TR and rejects unsupported accounts according to actual backend capabilities.

### BIP86 acceptance build and retest entry

Product builds enable Keycard `P2TR` by default. The `keycard-bip86-acceptance` feature in `oms-ffi` is currently empty on the Rust side and does not gate functionality. Evidence for the dedicated internal acceptance build remains separate from product candidate packages:

```bash
cargo test -p oms-ffi --features keycard-bip86-acceptance --locked
"$OMS_GRADLE" -p app-android --offline -Poms.keycardBip86Acceptance=true assembleDebug assembleDebugAndroidTest
```

The Gradle property accepts only `true` or `false`, defaulting to `false`. Currently it only isolates the acceptance Debug build's artifact directory and version suffix: the acceptance build can only build Debug, native libraries go to a separate directory, and `versionName` has the `-keycard-bip86-acceptance` suffix, which formal candidate checks reject. `./ci/check-all.sh` includes both Rust test commands.

For physical-card retesting use the separate-output-directory command in [Keycard signing and independent verification](#keycard-signing-and-independent-verification). Specify `--case p2tr` for single-signature, and after separate authorization `--case p2tr-resume` for resumption; neither may omit `--case`. The script reads account `m/86h/1h/0h`, imports a read-only wallet, constructs a Taproot spend, signs with `oms-cli sign --keycard --type p2tr`, and submits it to Core and headless Sparrow. `p2tr-resume` simulates removal after the first signature, reauthorizes the same card, and signs only unfinished items. Compare software-derived addresses against `test-vectors/bip/bip86.json`; for physical cards, import the same xpub in Core / Sparrow and compare addresses individually.

Phone optical steps: In the final candidate package choose the Keycard BIP86 account → export account QR → import the same-path account in Sparrow and compare the first receive address → construct a PSBT → scan and review on the phone → enter the transaction PIN and tap to sign → return the signed QR → finalize in Sparrow and have offline Core accept it. Before release, follow the [release regression rules](release-testing.md#3-regression-by-change-and-evidence-reuse) to reuse valid evidence for the target card combination or retest affected paths. Combinations lacking evidence remain pending.

### Android two-tap flow

- `cargo test --locked -p oms-ffi keycard_tests`: Probe-handle confirmation, cancellation, expiry, reuse, and APDUs on card substitution and handshake failure.
- `cardIdentityChecks`: Reject and erase PIN input before identity confirmation, do not enable PIN after protocol failure, and reject late NFC callbacks after cancellation.
- `keycardRegistryChecks`: Use public test identities, SDK vectors, and local OpenSSL for live handshake signatures. Check backup parsing, confirmation before recovery, PIN-free fresh handshake, wrong-card rejection, callbacks after cancellation, storage read/write failure, rejection of corrupt records and confirmed rebuild. For unenrolled risk authorization, ordinary confirmation cannot authorize; cancellation or expired callbacks send no PIN; a bad CCM tag after the second-tap fresh handshake closes the channel.
- Workspace tests also check that neither first nor subsequent taps retain PIN, signing response CCM failure neither delivers a signature nor resends, and public wallet data matches BIP84 vectors.
- Device suites `keycardregistry` and `keycardunknown` are in [Android Device Acceptance section 3](android-device-testing.md#3-card-flows-and-session-process-suites).

Record same-card two-tap, card substitution, risk confirmation, manual PIN entry on later taps, independent account checks, and optical round trips separately on physical cards.

### Card identification and factory reset

- `cargo test --locked -p oms-signer-keycard reset_tests`: Scripted cards and pinned vectors generated by `generate-reset-vectors.py` check absent identity, main Applet / IdentApplet mismatch, blank card, absent reset capability, confirmation rejection, no command for wrong card or bad handshake, one submission, read-only verification after lost response, no resend on cancellation or repeated taps, and no writes during read-only verification.
- `cargo test --locked -p oms-ffi keycard_manage_tests` and `cargo test --locked -p oms-ffi factory_reset_tests`: FFI model dispatch, target tag, absent-identity result, identity mismatch rejected before handshake, and progress fields.
- `keycardManageChecks`: Management identification branches, initialization state, read-only verification and clearing of pending markers, record read/write failures, and late callbacks. `keycardRegistryChecks` also checks registry preflight before writing a new identity; `cardResetChecks` checks marker creation before Keycard submission, rejection while a marker exists, and removal after read-only verification.
- Device suite `keycardmanage 0` / `1` / `2`: See [Android Device Acceptance section 3](android-device-testing.md#3-card-flows-and-session-process-suites).

Manually record physical-card two-tap flows, actual NFC card removal, post-reset state checks, and optical round trips.

### Production CA read-only evidence (desktop probe reference only)

The product does not enable automatic production-CA authorization; see [02 section 6](../../02-threat-model.md#6-keycard-security-boundary). When independently checking an official production card for the desktop read-only probe (`--production-ca`):

1. Prepare a production card with known provenance and no real funds and a PC/SC reader. Record model, source, known Applet version, and reader. Both Applet versions report `0x0400`; this field cannot distinguish patch versions.
2. Use the manifest-pinned official CLI to run `keycard --card-ca <candidate public key> --json info`, then separately compare the conflicting documented value. This command performs SELECT only. Confirm both runs use the same card, report `0x0400`, advertise Secure Channel capability, and return a 98-byte certificate. The candidate should match; the conflicting value should report unknown CA in JSON `certificate_verification_error`. Do not rely only on exit status. Use an explicit CA; do not set a card-public-key allowlist or test-card option.
3. Run `oms-cli keycard-probe --reader <reader> --production-ca <candidate public key>` to verify the v2 handshake on the same connection and confirm the card holds the private key corresponding to the certificate. Do not send PIN, pair, or write at any point; reject immediately if v2 is not confirmed. Retain the public certificate and verification output for review, identifying tool commit and covered card version. An explicit official correction for the target Applet version may also justify a pinned anchor, but cannot replace physical-card handshake acceptance.
