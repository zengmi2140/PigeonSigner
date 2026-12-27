<!-- source-sha256: 26b251d03dae307ae137aa188d8dcee1c5c1d5664f7e82fab6d6c7ba93e0db63 -->

# Pigeon Signer: Satochip Protocol

> **Audience**: Developers, agents, and auditors implementing or reviewing the Satochip card backend, FFI, and physical-card tests.

Signing plans and account matching follow [04 Interfaces and Specifications](../04-interfaces.md); the cross-family model, identity storage, entropy mixing, and credential sessions follow the [Shared Card Interface](card-interface.md). See [02 section 5](../02-threat-model.md#5-satochip-security-boundary) for the security boundary and [Test Results and Coverage](../development/testing/evidence.md#compatibility-and-validation-scope) for tested combinations.

## 1. Supported Versions and Protocol Sources

This specification covers **0.12 / Applet 0.5** and **0.16 / Applet 0.1**. Both are implemented by `oms-signer-satochip`, which depends only on the `CardChannel` trait (`oms-pcsc` implements it on desktop, `IsoDep` on Android). Seed reset, 2FA, and card label configuration are not implemented and require external tools.

- **Removed commands (0.16)**: `0x6F`, `0x71`, `0x6E`, `0x40`, `0x48`, `0x74`, and `0x75` return `0x9C26` on 0.16 and are not used by this project.
- **MuSig2 (0.16)**: The pinned version provides `Musig2GenerateNonce (0x7E)` and `Musig2SignHash (0x7F)`. These are a basic n-of-n scheme, not a substitute for arbitrary 2-of-3 threshold signing; this project neither uses them nor includes them in multisig capabilities.
- **NDEF Applet (0.16)**: A 0.16 card also has an NDEF application, which may prompt the system to open `satochip.io` in a browser when read. The app's foreground reader mode enables `FLAG_READER_SKIP_NDEF_CHECK` and is unaffected.

**Protocol and reference implementations**:

| Project | Language | Purpose |
| --- | --- | --- |
| [SatochipApplet](https://github.com/Toporin/SatochipApplet) | Java Card | Card-side source of truth for command byte layouts, SW errors, channel derivation, and policy logic (0.16 is based on `Satochip.java`, `SecureChannel.java`, and `CHANGELOG.md` at pinned commit `048d789af6581d0391a1581358f28db0c4915230`) |
| [pysatochip](https://github.com/Toporin/pysatochip) | Python | Readable reference implementation (`SecureChannel.py`, `CardConnector.py`) and independent desktop oracle |
| [Satochip-Java](https://github.com/Toporin/Satochip-Java) | Java | Reference for NFC timeout and reconnection handling |
| [SatochipSwift](https://github.com/Toporin/SatochipSwift) | Swift | Reference for iOS CoreNFC integration |

See [`test-vectors/satochip/`](../../../test-vectors/satochip/README.md) for matching source, digests, and field-level vectors.

## 2. Card Identification and Status Parsing

The backend defines its own `CardProfile { V0_12, V0_16 }` (not included in `oms-signer-api`), determined exclusively by read-only identification and used throughout all parsing for that tap. Signing, initialization, and factory reset share one status parser.

- **Identification**: Send plaintext `SELECT` (Satochip AID), without a PIN, secure channel, or write, and close the channel when finished.

| Item | 0.12 / Applet 0.5 | 0.16 / Applet 0.1 |
| --- | --- | --- |
| `SELECT` response | Empty data + `0x9000`; follow with `GET_STATUS` | Returns the same 18-byte status as `GET_STATUS` directly |
| Status length | 12 bytes | 18 bytes: `[0..4]` version; `[4..8]` PIN0 and PUK0 attempts remaining (`[6]`, `[7]` always 0); `[8]` 2FA; `[9]` seeded; `[10]` setup; `[11]` secure channel required (always 1); `[12]` NFC policy; `[13..18]` Schnorr / Nostr / Liquid / MuSig2 / randomness policies (0 enabled, 1 disabled, 2 blocked) |
| NFC policy disabled or blocked | No such field | Contactless `select()` throws `0x9C48` (SW does not distinguish disabled from blocked) |

- All other combinations, lengths, versions, or field values return `UnsupportedProtocol` / `UnsupportedApplet` / `InvalidResponse`.
- **Session and cross-family locking**: The `CardModel` identified or manually selected by Android is passed into the session as the expected profile. Reject a mismatch on subsequent taps before sending the PIN (`VersionMismatch` / `ProfileMismatch`). Cross-family probing is centralized in `oms-ffi`'s `CrossFamilyCardProbe` and `identify_card_for_management` ([Shared Card Interface](card-interface.md#1-card-model-and-model-rules)). Initialization and factory reset each determine the profile automatically in their first read-only `inspect` tap (`inspect_initialization_card_auto` / `CardResetSession::new_auto()`), without an extra tap.
- **Unauthenticated boundary**: Neither `SELECT` nor `GET_STATUS` is protected by channel response authentication. They can select rules, inform, or reject, but cannot independently prove the authenticity of card configuration, identity, or state.

## 3. Secure Channel and Identity Confirmation

The phone generates an ephemeral secp256k1 key pair and initiates plaintext `INIT_SECURE_CHANNEL`; the card returns an ephemeral public key and handshake signatures. Both sides perform ECDH with the ephemeral keys and derive an AES-128 key and request MAC key. The `Authentikey` verifies the handshake signature and card identity. Subsequent commands are encrypted inside `PROCESS_SECURE_CHANNEL`. Cryptographic primitives come from `secp256k1` (ECDH) and RustCrypto (`aes`, `cbc`, `hmac`, `sha1` / `sha2`); SHA-1 is used only for legacy protocol request-MAC interoperability, not transaction digests or signature-security decisions.

| Item | 0.12 / Applet 0.5 | 0.16 / Applet 0.1 |
| --- | --- | --- |
| `INIT_SECURE_CHANNEL` response | `[x \| self-signature \| authentikey signature]` | Appends `[coordx_size(2) \| authentikey_coordx(32)]`, which must end exactly at the response boundary. Recover `Authentikey` unambiguously from coordinate and signature and verify it |
| Identity read commands (`0x73`/`0xAD`/`0x98`) | Require prior PIN; first-tap identity of an unenrolled card is recovered from two handshake signatures instead | No PIN required (`0x73` returns `0x9C14` before seeding); initialization, reset, and similar flows cross-check identity with `0xAD` |
| Effect of a new secure channel on PIN | PIN state remains until deselect | Logs out PIN and closes old channel (operations requiring PIN must reverify in the new channel) |
| Client request | Random IV, length, AES-CBC ciphertext, and HMAC-SHA1 | Same |
| Card response | Random IV, ciphertext length, and AES-CBC ciphertext only; **no response MAC** | **Still no response MAC** |
| No-data response (`VERIFY_PIN`, `SETUP`, `0xFD`) | Outer `0x9000` only, no encrypted envelope | Same |

- **`BIP32_GET_AUTHENTIKEY` (`0x73`) response**: Contains only `x_coordinate_length(2)=32 || x_coordinate(32) || signature_length(2) || self_signature(DER)`. Verify the signature and recover the compressed public key from the 32-byte X coordinate; do not parse it as a 64-byte uncompressed point.
- **Identity probing and account reading when adding a wallet**: On the first tap, `SatochipIdentityProbe` identifies and performs PIN-free `INIT_SECURE_CHANNEL` on the same connection, verifying the handshake against all same-model `Authentikey` candidates in the local registry. A registered match locks the public key immediately; the second tap uses `authorize_locked` (verify a fresh handshake before sending PIN). Without a match, recover the self-reported `Authentikey` without submitting a PIN and, after user confirmation, also use `authorize_locked`. All subsequent channels in the session must verify the locked `Authentikey` before sending a PIN. The card `Authentikey` and BIP32 master-key fingerprint are not interchangeable.
- **Recovering identity on the first `0.12` tap**: The handshake response contains no `Authentikey` coordinate; one ECDSA signature recovers multiple candidate public keys. Without a registry match, send `INIT_SECURE_CHANNEL` again on the same connection with a fresh ephemeral public key, recover and individually verify candidates from each response's `Authentikey` signature, and intersect the sets. Use the key only if exactly one remains. If empty (different identities) or more than one (such as replay of the same response), return a protocol error and close the channel; do not retry automatically or send PIN first. A registered match requires only one handshake. The first tap is read-only and sends no PIN. The `0.12` Applet does not limit consecutive handshakes; the latter replaces the previous session. This is based on pinned source; see [Test Results and Coverage](../development/testing/evidence.md#compatibility-and-validation-scope) for physical-card acceptance.
- **Compensation for missing response MAC and fail-closed handling**: Rebuild the secure channel on every tap; never reuse session keys or IVs across taps. Do not call a response without a MAC authenticated. Verify all embedded signatures (handshake, `Authentikey`, derived child-key self-signature, and `0x9A` challenge signature), exact lengths, padding, data structures, and outer `SW == 0x9000`:
  - For `0x73`/`0xAD`/`0x6C`, `0x6D` (chain code and public key), `0x7C` (Schnorr tweak), `0x7A`/`0x7B` (ECDSA / Schnorr signatures), and `0x98` (cross-checked with `0xAD`/`0x73`), even flipping `IV[0..12]` while passing CBC decryption and PKCS#7 padding is caught by embedded signatures, expected identity/xpub comparisons, and independent `oms-core` signature verification.
  - `SELECT`/`GET_STATUS`, factory reset, and `VERIFY_PIN`/`SETUP` return unauthenticated status words (`SW`). Use them only to fail closed and prevent silent downgrades.
  - Any envelope, counter, decryption, or signature verification error immediately closes the channel and zeroizes session keys without automatic retry. `InvalidEnvelope`, `Counter`, and `Decryption` all map to `InvalidResponse` (`SignerError::Internal` at the signing boundary), exposing no decryption or padding oracle distinction.

## 4. Account Reading and Signing

When adding a wallet, bind identity and read the account initially as described in [section 3](#3-secure-channel-and-identity-confirmation). For saved and temporary wallets, after each transaction is reviewed and confirmed, perform these steps in one tap:

1. Plaintext `SELECT` (plus `GET_STATUS` on 0.12); check model, setup, seeded state, and disabled 2FA. On 0.16 also check NFC policy is 0.
2. Establish a fresh channel with `INIT_SECURE_CHANNEL` and first verify its handshake signature with the locked `Authentikey`. On failure immediately close without sending PIN. A signing flow with locked identity does not need a separate `0xAD`.
3. Send `VERIFY_PIN` once inside the channel (`P1=0x00`), check actual script capabilities, and read and recheck the complete account with `get_account`. Derive, compare expected public keys, and sign each item according to the plan.

To resume interrupted signing, tap again, repeat identity, PIN, and account checks, and sign only unfinished items. See [02 section 2.2](../02-threat-model.md#22-transaction-authorization-and-resumption) for recovery PIN conditions.

| Command | Purpose and version details |
| --- | --- |
| `VERIFY_PIN` (`0x42`) | Verify PIN; success is outer `0x9000` only, without data. On 0.12, `P1` is the PIN number. On 0.16, `P1` must be `0x00` |
| `BIP32_GET_EXTENDED_KEY` (`0x6D`) | Derive an extended public key by path. The 0.12 response returns chain code, child public-key X coordinate, child self-signature, and `Authentikey` signature. Verify both signatures and recover parity from the self-signature; never trust an unverified X coordinate. The 0.16 response has the same format |
| `SIGN_TRANSACTION_HASH` (`0x7A`) | ECDSA-sign a 32-byte hash. 0.16 does not guarantee low S; the client runs `normalize_s` before verification |
| 0.16 BIP86 Schnorr (`0x7C` / `0x7B`) | For each item, derive on the same tap, then `0x7C` (`FF/00`, data `00`) and `0x7B` (`00/00`, 32-byte digest). Do not reuse derivation state from before card removal; reject when Schnorr policy is disabled or blocked |

- **Derivation cache and `0x9C13`**: 0.12 caches derived paths on card (use different paths to measure performance). On 0.16 a derived key lives only for the connection; signing with `P1=0xFF` after disconnection returns `0x9C13`. Each signature must therefore first derive and check the expected public key on the same tap. `0x9C13` ends the channel as a protocol failure, without automatic retry.
- **Independent verification**: `oms-core` independently verifies every returned signature against the expected public key ([architecture invariants](../../../AGENTS.md#架构不变量违反任何一条即为缺陷)); BIP86 uses the output public key independently computed by core ([04 section 3.4](../04-interfaces.md#34-singlesig-account-types)).

## 5. Initialization and Card Writing

Initialization is independent of `Signer`, `oms-core`, and signing-state checks. `oms-signer-satochip` accepts only a 64-byte seed, user PIN, and expected public account information (without depending on `bip39`), assembled by `oms-ffi`; the shell receives only word indices, progress, and public results. It sends no personalization commands (`0x92`, `0x94`, `0x99`), factory certificate command (`0x93`), seed reset, 2FA, or card label commands.

| Command | INS | Purpose and version details |
| --- | --- | --- |
| `SETUP` | `0x2A` | Authorize with factory default PIN, write user PIN0, phone-random PUK0 and PIN1/PUK1, and memory and ACL parameters. 0.16 ignores default PIN and pin1/ublk1 fields, requires PIN/PUK retry counts in 1–16, and reads only through PUK |
| `EXPORT_PKI_PUBKEY` | `0x98` | Read 65-byte uncompressed `Authentikey` (PIN required on 0.12, not on 0.16) |
| `EXPORT_AUTHENTIKEY` | `0xAD` | Read `Authentikey` (PIN required on 0.12, not on 0.16) |
| `BIP32_IMPORT_SEED` | `0x6C` | Write 64-byte BIP39 seed (passphrase already incorporated; PIN required; existing seed returns `0x9C17`; 0.12 permits 0–64 bytes, 0.16 permits 16–64 bytes) |

Both versions share one foreground authorization scope. Setup, entropy retrieval, and writing each use separate tap channels; PIN and locked identity remain only in the current Rust initialization session (no persistent NFC connection or storage):

| Stage | State, command, and authorization order | Secret and result handling |
| --- | --- | --- |
| Set up card | `SELECT` (including `GET_STATUS` on 0.12) → secure channel → `SETUP` if needed (set a new PIN if not setup; enter existing PIN if setup but unseeded) → `VERIFY_PIN` → compare `0x98`, `0xAD`, and handshake identity (no entropy retrieval) | Lock `Authentikey`, silently add default card name to “My Cards,” retain session PIN, and close channel; reject writing to an already seeded card |
| Select generate / import | Existing backup import (12/24 words; see [Shared Card Interface](card-interface.md#31-mnemonic-import-and-passphrase-entry-oms-card-provisioning)) does not retrieve card entropy. For new mnemonic generation (fixed 24 words), see [section 6](#6-card-randomness) | Returning from mnemonic page to source selection does not clear `SETUP`, but clears this attempt's mnemonic, display buffers, verification, passphrase, write material, and card entropy while retaining PIN and identity |
| Confirm card write | After confirmation, fresh tap → verify locked-identity handshake → automatic `VERIFY_PIN` → `IMPORT_SEED` (reject a card that has not completed setup; do not send `SETUP`) | Transfer PIN authorization once only; immediately erase the seed once a successful response is checked against the locked `Authentikey` |
| Independent readback | Derive using the frozen network (mainnet `m/84h/0h/0h`, Signet `m/84h/1h/0h`) and its `/0/0` child public key; compare byte-for-byte with independently derived `oms-card-provisioning` results (fingerprints are display only) | On match, clean up secrets and exit the `:session` process according to [02 section 4](../02-threat-model.md#4-secret-handling-and-lifecycle) |

**Concurrency and interruption**: At most one card command may be in flight; repeated taps or callbacks must not write concurrently; discard late responses after cancellation. The pinned Applet changes persistent fields before setting the setup flag in `SETUP`; `GET_STATUS` always reports zero PIN attempts while not setup.

- Card removed before `SETUP` is sent: tap again and restart. If sent without a response, do not automatically resend or try default and user PINs in turn. On retap, if setup is complete, continue as “setup, unseeded”; if still not setup, treat it as potentially partially written, stop, and suggest external diagnosis.
- No response after `IMPORT_SEED` is sent: outcome unknown; retain the pending seed only in the current foreground session. Retapping requires a handshake verified against locked identity and `VERIFY_PIN`. Continue this write only if the card reports empty; if already seeded, perform read-only verification and stop on mismatch. Ordinary loss of focus clears the seed and exits; only target public identity and expected account are handed off in main-process memory for read-only verification after PIN re-entry ([Shared Card Interface](card-interface.md#5-read-only-checks-after-interrupted-card-writes)).
- Once the successful `IMPORT_SEED` response is checked, the seed has been erased; later interruptions permit only a read-only check after retapping the same card.

## 6. Card Randomness

For both versions, whenever the user explicitly selects generation of a new mnemonic, a fresh tap verifies the handshake with the locked `Authentikey`, automatically sends `VERIFY_PIN`, and reads 32 bytes of card randomness. Previous entropy is not reused. Mix it with 32 bytes of phone CSPRNG output via domain-labeled SHA-256 as described in the [Shared Card Interface](card-interface.md#32-entropy-mixing-and-generation-entry-points) to generate exactly 24 words.

| Item | 0.12 / Applet 0.5 | 0.16 / Applet 0.1 |
| --- | --- | --- |
| Command | `CHALLENGE_RESPONSE_PKI` (`0x9A`), with 32-byte host challenge (requires setup and PIN0) | `GET_RANDOM` (`0x30`), `P1=0x20`, `P2=0` (conventional encoding; firmware does not validate P2; requires setup, verified PIN, and enabled randomness policy) |
| Response and checks | `random32 \|\| sig_len(2) \|\| DER_sig`; require exact length and verify ECDSA-SHA256 signature over `"Challenge:" \|\| random32 \|\| host_challenge` using locked `Authentikey` to prevent tampering and replay | Exactly 32 bytes after decryption; **no response MAC or embedded signature**. Tampering with `IV[0..12]` can silently alter decrypted bytes; integrity is backstopped by mixing in the phone CSPRNG |
| Determining unavailability | 12-byte status has no policy bit; treat `0x6D00`/`0x6A81`/`0x9C4A` as unavailable | Do not send `0x30` when status policy is `1` (disabled) or `2` (blocked). Treat `0x9C4A` with policy enabled as unavailable (unauthorized returns `0x9C06`) |

- `0x9C4B`, `0x9C06`, `0x9C21`, length/decryption/signature errors, and other unexpected SWs are retrieval failures, with no silent downgrade. Generate 24 words from the phone source alone only when card entropy is unavailable or retrieval failed, the session remains valid, and the user explicitly confirms fallback for this attempt. Confirmation does not carry across attempts; another generation must first try a card tap. Do not offer fallback confirmation when prerequisites such as PIN are missing or before entropy retrieval returns a result. Terminal errors such as wrong card or version mismatch must end authorization and cannot lead to fallback.
- Communication failures such as card removal, timeout, or `Transport` retain the session PIN and allow an explicit retry. Non-communication entropy failures erase the PIN; retry or writing requires re-entry and cannot change locked identity. Submit PIN at most once per tap.
- `CardRandom` and `ExternalEntropy` are centralized in their respective `secret` modules (`Zeroizing`, no `Clone`, redacted `Debug`, and Drop erasure tests), consumed once, and actively cleared without relying on GC.

## 7. Changing PIN

See the [Shared Card Interface](card-interface.md#4-cross-family-pin-change-and-keycard-puk-unblock) for the cross-family session and unknown-outcome handling.

**Satochip `CHANGE_PIN` (`INS 0x44`)**:

- APDU: `CLA=0xB0, INS=0x44, P1=0x00, P2=0x00`, encrypted via `PROCESS_SECURE_CHANNEL`, with payload `[old_len(1) || old_pin || new_len(1) || new_pin]`. Length rules match the user PIN: 4–16 bytes.
- Success is `0x9000` with empty data (**no response MAC**). Error status words include `0x63C0 | remaining`, `0x9C02` (wrong PIN; use card status when no detailed remaining count is available), and `0x6983` (PIN blocked). Satochip does not support in-app PUK unblock after PIN lockout.
- **Both versions**: Verify or extract `Authentikey` without submitting a PIN on the first tap. On the second, after old and new PIN entry, first verify a fresh handshake using the same `Authentikey`, then send `VERIFY_PIN` followed by one `INS 0x44`.

## 8. Factory Reset

Independent of initialization and `Signer`, this supports only cards without 2FA enabled (an existing seed or blocked PIN is allowed; blank cards do not need reset), without the old PIN or PUK. See [02 section 5.2](../02-threat-model.md#52-factory-reset) for security decisions and irreversibility. `CardResetProgress` reports five total steps for 0.12 and one for 0.16 (`model` is empty and `total_steps` is 0 before automatic identification).

| Item | 0.12 / Applet 0.5 (five plaintext rounds) | 0.16 / Applet 0.1 (one encrypted command) |
| --- | --- | --- |
| Identify and lock | `SELECT` + `GET_STATUS`; record nonempty NFC `tag_id` within the session to prevent accidental swaps (not cryptographic authentication) | `SELECT` returns 18-byte status → `INIT_SECURE_CHANNEL` → recover `Authentikey`, cross-check with PIN-free `0xAD`, and lock it; also record `tag_id` |
| Reset command | Five consecutive power cycles; each round sends only `SELECT` and plaintext `B0 FF 00 00` (no secure channel; do not insert `GET_STATUS`/handshake/PIN, which would interrupt the count) | Check `tag_id` → `SELECT` → `INIT_SECURE_CHANNEL` and verify handshake using locked `Authentikey` → record “unknown outcome” → send `B0 FD AA 55` once in the channel (plaintext `0xFF` is rejected) |
| Expected response | Accept only empty data and `FF04`, `FF03`, `FF02`, `FF01`, `FF00` in sequence (a local exception to the `0x9000` rule for this flow). Close each round and wait for platform card-removal notification and about one second of debounce | Outer `0x9000` and no response data |
| Completion verification | After final `FF00`, start another tap with `SELECT` + `GET_STATUS`, requiring `setup=false`, `seeded=false`, `2FA=false` | Send plaintext `GET_STATUS` on the same tap, requiring `setup=0`, `seeded=0`, `2FA=0` |

**Shared interruption rules**: Record “possibly modified” before sending. Card removal, timeout, readback failure, or cancellation never causes automatic resubmission; enter “pending read-only confirmation” and allow only a new read-only tap. If still setup, re-identification and confirmation are required before retrying. Ordinary loss of focus uses `CardResetSession.interrupt` to revoke authorization and close NFC, then reads the final outcome after in-flight work finishes. At most one operation is active; late callbacks are discarded, and progress is not persisted.

## 9. Error Mapping and Interruption Handling

- **PIN sessions and power**: After disconnection or timeout, do not automatically reverify PIN on the same channel. Map to a resumable interruption (`CardChannelFailed`); PIN re-entry follows [02 section 2.2](../02-threat-model.md#22-transaction-authorization-and-resumption). Consecutive derivation and signing may trigger `TagLostException`; test actual device/card combinations.
- **Context limits**: `0x9C4B` comes from `setFeaturePolicy()` modifying a blocked feature; `0x9C49` comes from `setNfcPolicy()` modifying blocked NFC (this project sends neither). The distinction between disabled and blocked comes only from status fields, not from `GET_RANDOM` or `SELECT` SWs.

| SW / condition | Mapping and handling |
| --- | --- |
| `0x9C48` from `SELECT` | `NfcDisabled`: NFC unavailable; use a reader and external tool. SW does not distinguish disabled from blocked |
| `0x9C4A` from `GET_RANDOM` | Feature unavailable; use explicit phone fallback. Distinguish disabled/blocked only from status fields |
| `0x9C49` from `SELECT`, `0x9C4B` from `GET_RANDOM` | Unexpected SW for the corresponding command in the pinned version; fail closed. Not evidence of a blocked feature |
| `0x9C13` | Derived key expired; end channel as protocol failure |
| `0x9C26` | Command deprecated; internal error (this project should not send it) |
| Invalid 0.16 status length, value, or handshake tail | `InvalidResponse`, end channel |
| Actual profile differs from selected version | `VersionMismatch` (`UnsupportedVersion` for an unsupported configuration); reject before PIN |
| Subsequent handshake cannot be verified with locked `Authentikey` (0.12 / 0.16) | Session-level `InvalidCardIdentity`; reject and close channel before PIN |
| Any of five account fields read on a later tap differs from current wallet | Session-level `CardWalletMismatch`; close channel, clear session PIN, retain original wallet |
| Card removal, timeout, or transport failure while reading account on a later tap | `CardChannelFailed`, handled as a resumable interruption (PIN retention limited by [02 section 2.2](../02-threat-model.md#22-transaction-authorization-and-resumption)) |
