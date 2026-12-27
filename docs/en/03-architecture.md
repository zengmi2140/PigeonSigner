<!-- source-sha256: 19eb9ef2fd2efb2b95351ef700e4cb8921fca8c8f7b6716d7a9e94303519e46a -->

# Pigeon Signer: Architecture

> **Audience**: Developers, agents, and security auditors. Required reading before adding a crate or dependency or changing a module boundary.

This document defines module responsibilities, dependency direction, and trust boundaries. See [02](02-threat-model.md) for security conditions and risks, [04](04-interfaces.md) for interfaces and protocols, and [Code Navigation](development/code-navigation.md) for source entry points.

## 1. Core and Backends

`oms-core` decides whether a transaction can be signed, which inputs to sign, and how to verify results. Hardware-card backends read accounts and sign through `oms-signer-api`. `oms-ffi` assembles backends at compile time; Android handles interaction and platform capabilities.

Arrows point from the consumer to its direct dependency. The diagram shows only internal dependencies of the mobile product, excluding development tools, test dependencies, and external libraries.

```mermaid
flowchart TB
    APP["app-android"] --> FFI["oms-ffi"]
    FFI --> CORE["oms-core"]
    FFI --> INIT["oms-card-provisioning"]
    FFI --> SC["oms-signer-satochip"]
    FFI --> KC["oms-signer-keycard"]
    FFI --> API["oms-signer-api"]
    CORE --> API
    INIT --> API
    SC --> API
    KC --> API
```

- Within the workspace, core, `oms-card-provisioning`, and each card backend depend only on API. API depends on no other workspace crate. Card backends cannot call each other or depend on `oms-card-provisioning`.
- `Signer::sign` is blocking on the Rust side, asynchronous to the UI, and returns results one at a time through a listener. It supports interruption, cancellation, and resumption. Add a backend only in its new implementation and the assembly layer. If core, API, or an existing backend must change, stop and report first.
- Platform callbacks return along the runtime call chain. Rust accepts only types defined by the contract and must not depend back on Android or desktop adapters.

## 2. Deployment and Data Flow

### 2.1 From Transaction QR Code to Signed PSBT

| Stage | Data flow and trust boundary |
| --- | --- |
| Construction and import | A watch-only wallet such as Sparrow queries balances, constructs the PSBT, and handles broadcast. The dedicated offline phone exchanges public data with it only by QR code. Camera frames, QR payloads, and ownership asserted by a PSBT are untrusted. |
| Wallet establishment | The local account can only be read from a hardware card. A confirmed public profile can be loaded for offline review. Imported multisig configuration must match the local account and be confirmed by the user. A PSBT cannot create or modify a wallet. |
| Review and confirmation | Core independently derives against the current wallet and calculates input ownership, change, payments, and fees. Outputs not proven to be change are displayed as payments. Multisig without a complete descriptor receives only [limited verification](04-interfaces.md#33-current-wallet). Android displays core's conclusions and collects confirmation. |
| Authorization and signing | After confirmation, core locks a signing plan before calling the backend. FFI coordinates card taps and authorization, the card family checks identity, and core compares the complete account live. The backend passes paths, digests, and algorithms to the card according to the plan; routine private-key operations remain in the secure element. |
| Verification and return | Core independently verifies each signature using the expected public key before counting progress and writing it to the PSBT. FFI reports only verified progress. The phone returns the result by QR; finalization and broadcast remain with the watch-only wallet. |

The phone is responsible for trusted display and transaction parsing. A card handshake proves only possession of the corresponding identity private key; it cannot replace wallet ownership checks or user review. Signing and resumption rules are in [02 section 2](02-threat-model.md#2-transaction-wallet-and-authorization-security).

### 2.2 Card Initialization and Recovery

1. FFI organizes setup and identity locking by card type. When generating a mnemonic, FFI converts Satochip `CardRandom` or a Keycard challenge response to `oms-card-provisioning`'s `ExternalEntropy` and transfers it through a one-shot handle. Phone and card entropy are mixed only inside `oms-card-provisioning`. Importing a backup skips entropy collection.
2. Provisioning verifies the backup within the session and derives the seed to write and expected public account. FFI secret-input objects handle scalar-by-scalar passphrase input, display, and revision confirmation; the shell holds only opaque handles and short-lived zeroable data.
3. FFI passes card-writing material to the target backend. The backend handles protocol, same-card checks, and readback; results must be compared with independently derived public data. Matching readback does not prove trusted card provenance. See [02 section 4](02-threat-model.md#4-secret-handling-and-lifecycle) for secret cleanup and entropy-failure policy.

## 3. Platform and Development Tools

### 3.1 Android Processes and Platform Adapters

| Boundary | Responsibility |
| --- | --- |
| Main process | Home, network selection, saved-wallet details, public wallet profiles, and card records. It manages hardware Keystore keys and unlock state; Rust validates identity public keys, and failure must be reported. |
| `:session` process | Secret input, temporary wallets, transaction scanning and signing, NFC authorization, card initialization, and reset. Controllers manage lifecycle, gates, and page state; Compose renders and forwards user actions. |
| Process handoff | Same-UID Binder transfers bounded public configuration, verified public profiles, card-record requests, navigation, and cleanup results. Transactions, PINs, word indices, and private-key material do not cross processes. Further verification must wait for the old process to exit. |
| Platform interfaces | Core defines `QrScanner`, `QrCodec`, and parsing budgets; API defines `CardChannel`. FFI bridges codecs and card channels. Android passes public scan frames to `QrSession` and transports card bytes through `IsoDep`. |

Product Rust does not network, access the filesystem, or print. The Android camera accepts only public transactions, addresses, and multisig configuration; scanning seed QR codes is forbidden. See [02 section 3.2](02-threat-model.md#32-public-wallet-profiles-saved-on-the-phone) for profile protection and [section 4](02-threat-model.md#4-secret-handling-and-lifecycle) for focus-loss handling.

### 3.2 Desktop and Test Isolation

- `oms-cli` can read and write desktop PSBT files and export descriptors and addresses for comparison with Sparrow and Bitcoin Core. `card-init` calls `oms-ffi` to reuse the Android initialization session; reverse dependencies are forbidden.
- `oms-pcsc` implements only `CardChannel` and connects USB readers via PC/SC. Release the old exclusive channel before reconnecting. Card backends need not distinguish PC/SC from NFC.
- `oms-signer-seed-testing` provides a software signing test implementation and depends only on API and `oms-card-provisioning` within the workspace. Except for `oms-cli`, it may be used only as a `dev-dependency`. None of these three crates may enter the mobile release dependency graph.
- Fixed vectors and test doubles can verify transaction logic on desktop. Evidence for PC/SC real cards, Android, NFC, and optical interoperability is collected separately under [Testing and Acceptance](development/testing.md).

## 4. Module Layers

| Product module | Responsibility | Boundary |
| --- | --- | --- |
| `app-android` | Permissions, UI, processes, protected storage, camera, and NFC | Does not calculate transaction security conclusions, decide same-card identity, or maintain card-type rules. |
| `oms-ffi` | UniFFI bindings, backend factories, session and authorization handles, platform callbacks, and card management flows | Coordinates operations; does not introduce transaction policy or implement cryptography. |
| `oms-core` | PSBT v0, descriptors, address and change verification, review data, signature hashes and plans, signature verification and writeback, QR recognition and framing state | Uses backends only through API; holds no private keys and knows nothing of seeds, cards, NFC, PINs, or APDUs. |
| `oms-signer-api` | `Signer`, capability declarations, plans, results, errors, and `CardChannel` | Uses custom types and bytes; exposes no `bitcoin` or platform types. |
| `oms-card-provisioning` | Card-initialization mnemonics, entropy mixing, backup verification, passphrases, seeds, and expected-account derivation | Uses a dedicated thread for secret operations and overwrites its stack afterward. Does not implement `Signer` or provide general seed export. |
| `oms-signer-satochip` | Dual-version identification, secure channels, APDUs and status words, authorization, account derivation, signing, initialization, PIN changes, and reset | Card-management state machines are independent of the signing contract; version differences remain in the backend. |
| `oms-signer-keycard` | Identity and certificates, v2 channel, PIN/PUK, wallet reading and writing, ECDSA and BIP86 Schnorr, and reset | Identification, authorization, and management are separate; reading a certificate does not automatically grant trust. |

### 4.1 Card-Family Dispatch in oms-ffi

Source entry points across Android, FFI, and both backends are in [Hardware Card Code Navigation](development/code-navigation.md#3-hardware-cards-and-secret-handling). The signing layer extends through `Signer`. Each card family compiled into the product requires approval, so the set is closed. The assembly layer uses an enum and exhaustive `match` to let the compiler find missed dispatch points when a family is added.

- **Generic session.** Holds generation, revision, authorization, and wallet session. `CardIdentity` returned by initial authorization is opaque to the generic layer and passed unchanged to `authorize_locked` later. The generic layer does not interpret identity, compare public keys, decide trust, or convert card errors.
- **Card-family adapter.** Handles identity reconstruction, handshake and PIN order, card-type conversion, credential formats, retention conditions, and error mapping. `SessionPin` provides only a one-use zeroable copy. An unregistered temporary card does not retain a PIN across taps. Every card family locks identity before sending the PIN ([02 section 5](02-threat-model.md#5-satochip-security-boundary)).
- **Shell app.** Gets PIN length and selectable account types through `card_model_info`. Locked public keys are display-only. After user selection, check the backend's actual capabilities. The channel bridge transports bytes only and cannot make card-family decisions.
- **Management operations.** FFI coordinates initialization, PIN change, PUK unlock, and reset according to capabilities; card backends execute the protocol. One-shot authorization, cancellation, unknown outcomes, and read-only verification are independent of `Signer`. Android stores only public pending-check information permitted by the specification. See [Shared Card Interface](protocols/card-interface.md).

### 4.2 oms-signer-keycard Identification and Authorization Constraints

- **Read-only identification cannot authorize:** Identification sends no PIN, creates no secure channel, and writes nothing; it is used only for rejection or issuer classification. A certificate proves only a CA signature, not private-key possession. The product does not compile in a production CA automatic authorization anchor ([02 section 6.1](02-threat-model.md#61-identity-verification-and-signing-authorization)). Management entry points must cross-check IdentApplet and abort on mismatch.
- **Authorization order is a hard architectural constraint:** SELECT identification → issuer determination → v2 handshake → six-digit PIN. Do not produce PIN bytes before identity passes. Any failure closes the channel; retries require fresh identification and handshake.
- **Read-only public account and independent signature verification:** Never request a private key or master chain code. The backend checks the plan's public key and verifies locally; core still independently verifies against the plan. See [Keycard Protocol](protocols/keycard.md) for APDU bytes, TLV tolerance, status bits, error mapping, and BIP86 Schnorr commands, and [`test-vectors/keycard/`](../../test-vectors/keycard/README.md) for vectors and sources.

## 5. Architectural Invariants

1. **Single transaction policy.** Core handles all account scripts, ownership, change, digests, signing plans, and signature verification. Backends may only add rejection conditions; the shell cannot authorize. New singlesig address types follow the same division, with API carrying explicit algorithm and signing requests, including BIP86. See [04 section 3.4](04-interfaces.md#34-singlesig-account-types).
2. **Session binding.** Core holds a backend-independent transaction session bound to the local account, network, complete review data, and applicable wallet policy. FFI holds operation handles and authorization. Switching accounts increments the revision and revokes old requests.
3. **Progress and recovery.** Reviewed transactions, locked plans, and verified results are immutable in memory. Resumption rereads the account, checks expected public keys per input, and signs only unfinished items. Back from review abandons only the current transaction; cancellation while signing ends the session. Discard all late callbacks after cancellation. Secret sessions and temporary wallets do not survive restart.
4. **Secret ownership.** Rust sessions own secrets; there is no global seed singleton. All owned secret types use `Zeroizing`. The shell briefly handles only integers and zeroable byte arrays and zeros arrays immediately after passing them. Upstream and compiler copies are handled in layers as in 02.
5. **Replaceable platform capabilities.** Transaction logic can be verified on desktop independently of Android. Platforms inject only agreed capabilities; FFI assembles backends. Replacing the device channel, UI, or card family must not rewrite transaction security rules.

## 6. Technology Stack and Dependency Allowlist

| Layer | Technology and selection |
| --- | --- |
| Logic and build | Cargo workspace; Rust stable version pinned in `rust-toolchain.toml`. Android uses Gradle, Kotlin, and cargo-ndk to build and package native libraries for each ABI. |
| Bitcoin | rust-bitcoin handles PSBT, BIP32, signature hashes, and addresses. miniscript handles descriptors and multipath derivation, bip39 handles mnemonics, and secp256k1 provides curve operations and signature verification. |
| ECDSA signing | `oms-signer-seed-testing` uses the secp256k1 library's RFC 6979 deterministic nonce. Satochip generates nonces on-card; independently verify signature validity under [05 section 3](05-development-principles.md#3-verify-every-security-claim-with-an-independent-tool), without requiring identical DER bytes. |
| Secrets and errors | zeroize erases owned buffers; FFI uses zeroizing-alloc to erase Rust heap allocations on release. thiserror defines error types. |
| Card channels | Satochip uses RustCrypto AES-CBC, HMAC, and SHA. Keycard v2 uses HKDF-SHA256, AES-128-CCM, and secp256k1 public-key recovery. See [section 6.1](#61-rust-direct-dependency-allowlist) for randomness isolation and [05 section 6](05-development-principles.md#6-card-source-approval-and-independent-verification) for source approval. |
| Platform integration | UniFFI generates Kotlin/JNA bindings. Jetpack Compose renders, CameraX and zxing-cpp scan, Hummingbird handles UR, and BBQr uses the system Inflater for decompression. |

### 6.1 Rust Direct-Dependency Allowlist

The [dependency guardrail](../../ci/check-deps.py) checks direct dependencies and direction; [`deny.toml`](../../deny.toml) constrains sources, licenses, and advisories. Any addition or adjustment requires approval under [05 section 2.1](05-development-principles.md#21-source-approval-for-dependencies-and-test-vectors).

| Crate | Permitted in | Purpose |
| --- | --- | --- |
| `bitcoin` | `oms-core`, `oms-card-provisioning`, `oms-signer-satochip`, `oms-signer-seed-testing`, `oms-cli`, `oms-signer-keycard` | Bitcoin protocol; Keycard uses `hashes` for HASH160 fingerprints, `bip32` for xpub output, and BIP86 `TapTweak` calculation (`TapTweak` / `TapTweakHash`) |
| `miniscript`, `bip39` | `oms-core`, `oms-card-provisioning`, `oms-signer-satochip`, `oms-signer-seed-testing`, `oms-cli` | Bitcoin protocol |
| `secp256k1` | As above, plus `oms-signer-keycard` | Curve operations; Satochip 0.12 uses `recovery` to recover candidate identity public keys from the first-tap handshake; Keycard uses `recovery` to recover certificate CA public keys and the curve library to verify handshake signatures and calculate ECDH |
| `zeroize` | All crates | Secret erasure |
| `thiserror` | All crates | Error types |
| `uniffi` | `oms-ffi` only | FFI |
| `zeroizing-alloc` | `oms-ffi` only | Global allocator that zeroes on release; enable `reference_impl`, version at least 0.1.1 |
| `aes`, `sha2` | `oms-signer-satochip`, `oms-signer-keycard` | Secure-channel key and hash primitives |
| `cbc`, `hmac`, `sha1` | `oms-signer-satochip` only | Secure channel |
| `hkdf`, `ccm` | `oms-signer-keycard` only | Secure Channel v2 HKDF-SHA256 session-key derivation and AES-128-CCM envelope; `ccm` uses `default-features = false` and only as an AEAD primitive |
| `getrandom` | `oms-signer-satochip`; `oms-card-provisioning` only `src/entropy.rs`; `oms-signer-keycard` only `src/random.rs` | Card random values, BIP39 entropy, handshake ephemeral keys and HKDF salt, self-provisioned Keycard identity, one-time issuance key, and PUK |
| `pcsc` | `oms-pcsc` only | Desktop card readers |
| `clap` | `oms-cli` only | Command-line arguments |
| `hex` | Tests and `oms-cli` | Reading and writing test vectors |
| `serde_json` | dev-dependency only | Read JSON test vectors; use only `serde_json::Value`, without serde derive. Version at least 1.0.157 to include fixes for RustSec advisories 2026-0649, 2026-0650, and 2026-0659 |

Random-source isolation: Product Rust may use `getrandom` only at the entry points listed above. Keycard handshake ephemeral keys, HKDF salt, self-provisioned identity, one-time issuance keys, and PUKs must go only through `oms-signer-keycard/src/random.rs`; other modules or tests in that crate must not obtain randomness directly or use `rand`. See [Shared Card Interface](protocols/card-interface.md#32-entropy-mixing-and-generation-entry-points) for provisioning entropy mixing and `ExternalEntropy` construction restrictions.

Crates absent from the table must not be introduced, including `tokio`, `serde` (JSON test vectors use only the `serde_json` dev-dependency in the table), `rand`, `log`, and `anyhow`.

Only MIT / Apache-2.0 / BSD / CC0 / MPL-2.0 / Unicode licenses and crates.io sources are allowed. The sole exception is `bitcoin`'s transitive dependency `hex_lit` (compile-time hexadecimal literal macros, with no dependencies), which uses MITNFA (MIT plus “modified versions must not impersonate the original author”). `deny.toml` allows that one crate only, not the license globally.

The project itself is dual-licensed MIT / Apache-2.0; workspace `Cargo.toml` specifies `license = "MIT OR Apache-2.0"`. Android dependencies are reviewed against the same license list.

### 6.2 Selection Rationale

- Rust lets Android and future iOS reuse the same core; miniscript provides descriptors and BIP67 multisig derivation, and zeroize can erase owned buffers. The cost is a two-language and FFI build pipeline; see 02 for upstream and compiler-copy boundaries. Native UI directly integrates camera, NFC, permissions, and secure windows.
- Hummingbird and Sparrow use the same UR implementation. The shell handles BBQr fixed-header fragments per specification and uses the system decompression library; both are verified with fixed external examples. zxing-cpp handles high-frame-rate public QR codes without Google Play Services; the camera never scans seed QR codes.
- UniFFI provides Kotlin and future Swift bindings. bdk-ffi is only a build-engineering reference; BDK wallet components needed for chain synchronization and persistence are not introduced. There is no iOS project yet; platform and tool choices must be verified when it starts.
- The Satochip protocol layer is written in Rust for cross-platform reuse; the backend checks every response. Commands, pinned sources, and secure-channel limitations are in [Satochip Protocol](protocols/satochip.md).

## 7. Actual Dependencies and Reference Relationships

Section 6 maintains runtime dependencies and permitted uses. Versions and features are governed by approved Cargo/Gradle manifests and lockfiles; no duplicate dependency table is maintained here.

### 7.1 External Tools and Specifications

Sparrow is the watch-only wallet and interoperability target. Bitcoin Core, offline Ian Coleman, and a matching version of pysatochip provide independent oracles; sources and pinned versions are in ci/toolchain.json, source inventories under test-vectors/, and 05. Satochip Applet supplies protocol facts and simulated verification only; a simulated card cannot replace real NFC. Keycard Applet 4.0 / 4.0.1 and official keycard-go and keycard-cli provide Keycard protocol facts and oracles for read-only probes; pinned versions, file digests, and production/test CA anchors are in `test-vectors/keycard/sources.json`.

### 7.2 Behavior and Test References

SeedSigner / ShieldSigner provide transaction-review flows, QR behavior, and public test fixtures. This project reimplements them against specifications rather than porting their Python, embit, or Raspberry Pi platform layers. Approved behavioral differences are maintained in 04 and the corresponding vectors; identical behavior for every malformed input is not promised.

Pinned commits and source-file digests for PSBT and QR baselines are in [PSBT Vector Notes](../../test-vectors/psbt/README.md) and [QR Sources](../../test-vectors/qr/README.md). Pinned versions for Satochip protocol facts, Applet, and pysatochip are in test-vectors/satochip/sources.json. Satochip-Java, Swift, and others are references only for uses specified in 04 and cannot replace pinned protocol sources.

### 7.3 Reuse Principles

1. **Reuse cross-platform Rust libraries directly**, without reimplementing low-level Bitcoin cryptography.
2. **Port SeedSigner's security rules and signing flows**, rather than translating Python line by line.
3. **Prefer reusing test cases:** require the Rust implementation and baseline version to reach the same acceptance conclusions for the same PSBT.
4. **Strictly distinguish trusted and untrusted data:** trusted public account information from the backend independently verifies paths, inputs, and change asserted by the PSBT.
5. **Handle licenses:** SeedSigner, ShieldSigner (MIT), and Satochip-Java (Apache-2.0) code may be ported with copyright notices retained in `THIRD_PARTY_NOTICES.md`. SatochipApplet (AGPL-3.0), pysatochip (LGPL-3.0), Satochip-Utils (GPL-3.0), and SatochipSwift with no declared license are read or run as tools only; do not port or translate their code line by line. Keycard Applet (Apache-2.0), keycard-go, and keycard-cli (MPL-2.0) are likewise read or run as tools only, without porting or line-by-line translation.
