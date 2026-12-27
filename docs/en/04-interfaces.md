<!-- source-sha256: fef53ab593d2b6996115050f50f659cf7b8c7be5abe2c08cc0e10d126537cd0c -->

# Pigeon Signer: Interfaces and Specifications

> **Audience**: Developers and agents checking each requirement during implementation; auditors checking conformance.

This document specifies the public signing contract, platform abstractions, and transaction and wallet rules. Related subjects are in separate documents:

- QR formats and scanning budgets: [QR Codes and Data Exchange](protocols/qr-codes.md)
- Cross-family models, identity storage, provisioning entropy mixing, and credential management: [Shared Card Interface](protocols/card-interface.md)
- Card commands, secure channels, and version differences: [Satochip Protocol](protocols/satochip.md), [Keycard Protocol](protocols/keycard.md)
- Android UI language and fallback matrix: [Android UI Localization](development/android-localization.md)

## 1. Signer Contract

The contract answers only three questions. Its shape is designed for card backends, retaining interruption and resumption while keeping the calling convention backend-independent. The product assembles only hardware-card backends; the software signer in `oms-signer-seed-testing` is only for desktop development and regression oracles.

| Responsibility | Interface essentials | Hardware-card mode |
| --- | --- | --- |
| **Identity and capabilities** | Backend identifier; supported signing algorithms (ECDSA / Schnorr); supported script types | 0.12: three ECDSA types; 0.16 additionally supports BIP86 Schnorr according to policy (section 3.4); Keycard 4.0 supports three ECDSA types and BIP86 Schnorr |
| **Public account information** | `get_account(path) → xpub + master key fingerprint`. Used to establish the current wallet and verify that the backend account matches it during signing authorization (section 3.3). Core cannot request a seed or private key in any way | Derived on-card |
| **Sign according to plan** | Input: core-generated signing plan (derivation path, signature hash, expected public key, and signing algorithm per input). Output: signature results **returned individually** (success, failure reason, or unprocessed), with cancellation support. The backend may stop anywhere; core records verified progress within the current session and passes only unfinished entries on the next call | Round trip per input; disconnection can occur midway |

Rules:

- Signing is **asynchronous and incremental** to the UI. `Signer::sign` itself blocks on the calling thread and reports results individually through `SignProgressListener`, checking a cancellation token. FFI `Transaction.sign` / `resume` are likewise blocking work calls. Android runs them in a background coroutine; FFI reports core-verified progress through `TransactionObserver`. The UI thread does not perform blocking signing.
- All contract types are defined by `oms-signer-api`; no `bitcoin` crate objects, `IsoDep`, `pcsc`, or other platform types are exposed.
- **Backend interaction pages are not part of signer-api.** Core's flow state machine reports “control is with the backend” at authorization and signing; the shell maps hardware-card backends to PIN and tap pages. FFI and the shell coordinate card PIN, initial identity binding, and retapping while preserving the existing Signer contract.
- Core independently verifies every backend signature using the expected public key before marking it complete and writing it to the PSBT; the backend is not trusted to self-verify.
- The backend may reject signing for failed authorization, unsupported state, public key mismatching the plan, or internal error. It can only reject, not authorize content core has not approved.
- The contract was designed against three concrete implementations: the test seed double, Satochip (checked against pysatochip `CardConnector` and SatochipApplet commands), and Keycard (checked against keycard-go / status-keycard-java).

### 1.1 Signing Flow State Machine

Authorization and signing inside the box execute consecutively in one tap window; `oms-core` owns the remaining states and plan locking. The user first completes offline review and calls `Flow::confirm()` to lock immutable `confirmed_plan` and enter `Authorizing` (FFI `SignState::Authorizing`). Before any verified signature exists (`verified.is_empty()`), `Flow::cancel_authorization()` clears the confirmed plan and safely returns to `Review`. On the same tap connection, the card backend performs a PIN-free locked-card handshake, one PIN verification, `get_account` complete-account comparison, and individual signing in order. The edge from interrupted back to authorization is same-transaction-revision in-session resumption (bound to `tx_revision`), verified jointly by the fault-injecting test seed backend and both card simulators. Disconnection, timeout, and transport failure (`Transport`) retain verified entries; after retapping and rechecking the account, only unfinished entries are signed. Terminal errors such as PIN rejection, identity mismatch, or account mismatch immediately reject signing and erase the PIN.

```mermaid
stateDiagram-v2
    state "Import" as import
    state "Review" as review
    state "Signing plan locked" as plan
    state "Merge and verify" as merge
    state "Export" as export
    state "Rejected" as reject
    state "Interrupted (current transaction resumable)" as paused
    state "Single authorization and signing (four steps, one connection)" as backend {
        state "Authorize (① handshake identity ② one PIN ③ complete get_account check)" as auth
        state "Signing (④ sign individually, core independently verifies)" as signing
        auth --> signing
    }
    [*] --> import: scan / file
    import --> review: validation passes
    import --> reject: validation fails
    review --> plan: confirm() and bind plan
    plan --> review: cancel_authorization() (zero verified)
    review --> [*]: user cancels
    plan --> auth: submit card / backend channel
    signing --> merge: all inputs complete
    signing --> paused: communication interrupted (retain unfinished items)
    auth --> paused: ③ account-read communication interruption
    paused --> auth: retap same card (recheck complete account)
    paused --> paused: ordinary backgrounding (clear PIN, retain verified progress)
    paused --> [*]: cancel / process exit
    merge --> export: verification passes (erase PIN immediately)
    merge --> reject: signature or account failure (erase PIN immediately)
    export --> [*]
    reject --> [*]
```

## 2. Platform Interfaces

The following Rust traits isolate platforms and carry only bytes and project-specific types. See [03 section 3.2](03-architecture.md#32-desktop-and-test-isolation) for the desktop `oms-pcsc` adapter. `oms-ffi` currently provides external callback bridges for `QrCodec` and `CardChannel`; `QrScanner` is a core abstraction, while Android's scanner currently delivers public frames through `QrSession.receive`. There is no iOS project yet; platform adapter choices must be verified when it starts.

| Trait | Defined in | Responsibility | Android implementation | Desktop implementation |
| --- | --- | --- | --- | --- |
| `QrCodec` | `oms-core` | Animated QR frames ↔ payload bytes: UR framing and reassembly, BBQr reassembly and decompression. Implementations handle algorithms; core manages flow state and resource limits. Core handles single-frame and Specter framing itself | Hummingbird (UR); BBQr implemented in Kotlin, decompressed with `java.util.zip.Inflater` | Not needed; `oms-cli` directly reads and writes PSBT files |
| `QrScanner` | `oms-core` | Push recognized QR text frames to core. Public data only; the phone camera never scans seed QR codes (see [02 section 4](02-threat-model.md#4-secret-handling-and-lifecycle)) | CameraX + zxing-cpp | Not needed |
| `CardChannel` | `oms-signer-api` | `transmit(apdu: Vec<u8>) → Result<Vec<u8>>`; connection state; timeout setting; close | `IsoDep` | `oms-pcsc` (`pcsc` crate) |

Rules:

- Implementations do not interpret business meaning. `QrCodec` does not know what a PSBT is; `CardChannel` does not know what Satochip is.
- Return errors using types defined by `oms-signer-api` / `oms-core`; platform exceptions are converted in the shell.
- One `CardChannel` connection corresponds to one card tap; the upper layer re-establishes the secure channel after disconnection.
- Each `CardChannel::transmit` sends one complete APDU unchanged, without splitting or automatic retry. A command exceeding the platform's single-transmission limit (`IsoDep` `maxTransceiveLength` on Android) is rejected as `Transport` before sending; no bytes may reach the card.
- `CardChannel::close` is repeatable without error or another call to the platform connection. After close, `transmit` and `set_timeout` return `NotConnected` without touching the card, and `is_connected` returns false.
- `CardChannel::set_timeout` must accurately reflect platform capabilities. If call-level timeout configuration is unavailable, return `Transport`; a no-op must not report success. PC/SC in-flight limits are determined by the resource manager and reader driver; the caller has no configurable or reliably guaranteed deadline.
- Android maps `TagLostException` to `Disconnected`; other `transceive` `IOException`s, worker rejection, and interruption map to `Transport`. PC/SC failures are primarily `Transport`. Signing and resumption treat both as resumable card disconnection, preserving verified progress and allowing a retap. The same physical removal may fall into either category due to driver timing. Real-device distribution and whether a partial APDU already executed on-card remain untested; neither changes core's independent per-signature verification or export conditions.

## 3. Transaction and Wallet Specification

This section defines `oms-core` transaction validation, confirmation data structures, wallet policy, and singlesig account rules. See [01](01-product-specification.md) for product capabilities, [Test Results and Coverage](development/testing/evidence.md#compatibility-and-validation-scope) for verified scope, and [Testing and Acceptance](development/testing.md) for automated verification commands.

### 3.1 PSBT Validation Rules

Input is **PSBT v0**, covering **P2PKH / BIP44, P2SH-P2WPKH / BIP49, P2WPKH / BIP84, BIP86 P2TR key-path singlesig** and the limited ECDSA multisig in section 3.3. Core constructs `pkh`, `sh(wpkh)`, `wpkh`, or treeless `tr` output descriptors for singlesig according to type. With a complete descriptor, `miniscript::Descriptor` parses it and derives addresses. Core independently verifies backend signatures (normalizing ECDSA to low S) before merging into the PSBT; singlesig exports a trimmed result, while multisig preserves the original PSBT and existing signatures (see [QR Codes and Data Exchange](protocols/qr-codes.md)).

Use `psbt_parser.py` from pinned SeedSigner commit `e92c4ea60d36dec8a2dec978bac1100e3dbe5892` as the behavioral baseline (sources and digests in [PSBT](../../test-vectors/psbt/README.md) and [QR vectors](../../test-vectors/qr/README.md)):

- P2PKH and legacy P2SH multisig require `non_witness_utxo`; otherwise prefer `witness_utxo`, falling back to `non_witness_utxo`.
- When `non_witness_utxo` exists, verify that its txid equals the previous transaction referenced by the input and that the referenced output's amount and locking script match `witness_utxo`. Reject signing on any inconsistency.
- **Unverified input amounts and strict mode:** To accommodate watch-only wallets such as Sparrow, BlueWallet, and Nunchuk stripping SegWit `non_witness_utxo` for QR export, default compatibility mode allows SegWit inputs with only `witness_utxo` into review, distinguishing fee trust as follows:
  - Input amounts are cryptographically authenticated (`fee_verified = true`) for single-input transactions; transactions with `non_witness_utxo` on all inputs; transactions with exactly one local input awaiting signature (`owned.len() == 1`) where only that input lacks `non_witness_utxo` (every other external or already fully signed input has complete `non_witness_utxo`); and BIP86 Taproot transactions where all local inputs to be signed use the `DEFAULT`/`ALL` path. Whenever two or more local non-Taproot inputs await signing and any input lacks `non_witness_utxo`, never mark `fee_verified = true`.
  - Other multi-input transactions missing `non_witness_utxo` are marked `fee_verified = false` with `Warning::UnverifiedInputAmounts` (`unverified_input_amounts`) in default compatibility mode. If “Strict Fee Verification” is enabled (`require_non_witness_utxo = true`), core rejects review immediately (`missing_full_prevtx`).
- **Prevent repeat signing of the same `txid` across rounds in a session:** Active session memory (`SessionTxGuard`) records a public summary (`txid` and each input amount) for transactions with at least one verified signature in this session. In line with the stateless design of mainstream offline QR signers, it is not persisted or retained across process restart: temporary-use sessions retain it until leaving; a saved card-wallet profile destroys `:session` whenever signing completes or is abandoned and the user returns to wallet home, so it is not retained between transactions; independent multisig device sessions do not share state. On reimporting the same `txid` in the same session, reject review if declared input amounts differ (`conflicting_utxo_amounts`), or if the current or recorded transaction has unverified input amounts (`!fee_verified`, `repeated_unverified_tx`). Abandoning unsigned during review and resuming the original flow after card disconnection are unaffected.
- Input ownership: with a complete wallet descriptor, independently derive and compare public keys. PSBT-asserted derivation paths are hints only, not ownership evidence. See section 3.3 for descriptorless multisig's limited verification and risk disclosure.
- Change: independently derive and compare against the current descriptor's change chain (`/1/*`); display any output not proven to be change as an external payment.
- Fee = total inputs − total outputs; warn on abnormal fee rate.
- **Do not impose additional field requirements on PSBTs normally exported by Sparrow.** Within that constraint, well-justified checks that require no extra fields may be stricter than the baseline (ECDSA must be ALL, Taproot only DEFAULT/ALL, network consistency, derivation-path/account consistency, abnormal fee rate).
- Reject high-risk or unsupported inputs with a clear reason.
- Mixed inputs: inputs not matching the local account or wallet policy do not enter the signing plan and are not signed; show a review warning. Without a descriptor, say their wallet ownership is unverified. Reject review if no inputs satisfy local signing conditions.
- Fee warnings (warn only, do not reject): fee exceeds 25% of total non-change outputs (SeedSigner `HIGH_FEES_WARNING_THRESHOLD`) or fee rate is at least 120 sat/vB (fixed threshold in the ShieldSigner test suite). The offline device cannot see the mempool, so a fixed fee-rate threshold is used.
- When a change address index exceeds the maximum index of proven-owned inputs by more than 100, warn: “Change address #<index> is relatively far ahead; wallet recovery may require a wider scan range.” The index range warns of recovery risk. Descriptor-verified change is displayed as change and may be signed normally.

Every rule requires positive and negative test vectors in `test-vectors/`.

### 3.2 Transaction Confirmation Screen

All confirmation-page data comes from core's transaction review structure (`TransactionReview` / FFI `ReviewSnapshot`). The shell must never add amounts or calculate fee percentages itself.

| Field | Requirement |
| --- | --- |
| Transaction totals | Core supplies read-only summary fields: total external payments `total_payment_sat` / `total_payment_btc` / thousands-separated satoshi string `total_payment_sat_formatted`. Only when `fee_verified == true`, output verified total spending `total_spend_sat` / `total_spend_btc` / `total_spend_sat_formatted` (equal to `total_payment_sat + fee_sat`) and, when total spending is `> 0`, fixed-point `fee_percent` (e.g. `"0.06%"`). When `fee_verified == false`, all `total_spend_*` and `fee_percent` are `None`; the UI totals only verified external payments and separately marks the unverified fee with an amber warning, never mixing it into a verified total |
| External payments | List each non-change output separately: output index, complete address (fully viewable and checkable character by character), script type, and amount (BTC to eight decimal places and the core-provided thousands-separated satoshi string `amount_sat_formatted`) |
| Change | Output index, change-chain index, wallet script type, complete address and character-by-character check entry, amount (BTC to eight decimal places and core-provided thousands-separated satoshi string `amount_sat_formatted`), marked “Verified by this wallet's descriptor.” Outputs not proven as change are displayed as external payments |
| Fee | Absolute amount (`fee_sat` and thousands-separated `fee_sat_formatted`) and rate (`fee_rate` sat/vB); show percentage in verified warnings when fee or rate is abnormal. When `fee_verified == false`, the overview card identifies the declared fee, unverified rate, and “Do not sign repeatedly,” with an expandable explanation |
| Transaction attributes | When verified, list input count and `input_sat` (displayed in BTC); show nonzero `nLockTime` in review warnings. Network is represented by pre-import verification and the global Signet banner |
| Warnings and rejection reasons | Display based on core results. Without a descriptor, describe unmatched inputs as having unverified ownership and continuously display the limited-verification risk |

The user confirms core's frozen review data; the signing plan is generated from it, and any change requires reimport and review ([02 section 7](02-threat-model.md#7-test-isolation-and-security-review-checklist)). See [UI Guidelines](design/ui-guidelines.md#8-bitcoin-and-hardware-card-interactions) and [Page Flow](design/page-flow.md#5-transaction-review-and-signing) for layout, scroll-to-bottom gate, slide confirmation, and signed QR display.

### 3.3 Current Wallet

The current wallet is core's trust root for verifying input ownership, change, and receiving addresses. A session uses one current wallet. Network defaults to mainnet; mainnet and Signet are isolated by network and frozen within the session. A temporary wallet exists only in session memory.

**Receiving-address verification scope:** All addresses are derived locally from the current wallet descriptor. Pages list receiving and change chains (10 per page, indices `0–199`). When scanning an external address or `bitcoin:` URI, core searches only indices `0–199` on both chains of the current network and account. A match returns chain, index, and full derivation path. Otherwise state the searched range and advise against using the address; do not claim it definitely does not belong to the wallet.

**Public wallet profiles**

- `WalletProfile` has an independent ID and stores a 1–32-character name, creation time, mainnet or Signet, singlesig or multisig, script type, derivation path, eight-character uppercase master fingerprint, standard account xpub/tpub, and the complete identity public key and card type of the locally registered card. Saved local profiles bind only hardware signing cards. One card may be associated with multiple profiles. A native P2WSH profile can initially save the confirmed local account as pending configuration; after completion it stores the confirmed complete dual-branch descriptor with checksum. Singlesig has no such field.
- The public account for a profile is actually read from a hardware card and confirmed by the user. Blank-card initialization may create a profile with default P2WPKH account 0 only after locking card identity and successfully verifying complete account readback. When scanning to create a multisig profile, reuse only a confirmed account whose network, complete origin, and xpub match exactly; otherwise tap the card to verify the relevant account. Core validates multisig configuration and the user confirms the complete policy. On load core rechecks network, script, path, extended-public-key serialization, and complete multisig policy; the local origin and xpub must match exactly once. Read-only views can derive addresses, export public accounts, and preview PSBTs. A PSBT cannot create, modify, or replace a wallet profile. Signing authorization and resumption still require a live read and comparison of the complete backend account, including compressed public key, chain code, parent fingerprint, derivation path, and master fingerprint.
- `WalletProfileRegistry` serializes atomic updates in the main process and verifies readback. It supports a dual-mode hardware Keystore key policy with “Password Protection” off by default or optionally on (see [02 section 3.2](02-threat-model.md#32-public-wallet-profiles-saved-on-the-phone)). If the registry is corrupted or invalid, the app rejects loading it and offers a clear-and-rebuild recovery path. Both enabling and disabling protection require one system authentication; enabling also requires a secure system lock screen.
- Wallet color slots are 0–5 and card slots 0–2, each selecting the first unused slot across its entire registry; once exhausted, use the number of records before addition modulo the slot count. Slots persist with records. Old wallet payloads begin with a big-endian record count (0–256); new payloads begin with big-endian integer -1, version byte 1, and record count, with a big-endian integer color slot appended to each record. Valid old profiles receive slots cyclically by original whole-registry index; the next write rewrites the whole table. Envelope authentication, version, range, complete records, and EOF must all validate before use.
- Home dragging changes only temporary order. On release, reread the entire registry under the wallet registry write lock, validate that the target ID list is a complete permutation for the selected network, and replace only positions occupied by that network. Relocking, cancellation, or write failure clears temporary order; publish success only to the same unlocked session that initiated the operation. Home view preference is stored in `onboarding` (`deck` or `list`, default `deck`); color slots and order are in encrypted profiles.
- Initial completion writes only the original still-pending profile, retaining ID, name, and color slot. Creating another multisig wallet with the same public key allocates an independent profile ID, name, and color slot different from the source. The registry rechecks under its write lock and rejects duplicate configurations for the same account and card.
- Card details query saved wallet profiles on all networks in the main process by card type and complete identity public key (`AssociatedWalletsLookup.Ready` / `Unavailable`). Actual card deletion and Binder `CARD_REGISTRY_WRITE` share an atomic guard in the `WalletProfileRegistry` write-lock critical section; fail closed if associations remain, profiles are locked, reading fails, or identity changed. Starting credential management or reset from card details hands `HANDOFF_TARGETED`, `SELECTED_CARD_TARGET`, and `CARD_ASSOCIATED_WALLETS` to `:session` through `SessionHandoff`. Missing targeted data during child validation or Binder read failure immediately aborts the session without fallback. Targeted Satochip reset verifies `Authentikey` without submitting a PIN before `inspect`. Card-tool initialization and reset start `:session` using `SATOCHIP_INIT` / `KEYCARD_MANAGE` / `SATOCHIP_RESET` / `KEYCARD_RESET` respectively; unrecorded hardware identity does not cross processes. On registry-read error, `:session` falls back and supports rechecking via `openProfileId` before opening. Reset returns `resetResultUnknown` if focus or the gate is lost after the command is sent and the session exits.
- Signing from a **card** profile uses `WalletSession::open_card_profile(account, model, expected_identity)` to load the current network, account, complete policy, and bound identity offline with zero taps and zero PIN (`profile_locked` disables account and multisig policy changes). PSBT scanning and review are available offline. `Transaction::confirm` locks the plan and enters `SignState::Authorizing`; before a verified signature, `Transaction::cancel_authorization` clears the plan and PIN and returns to `Review`. After review confirmation and entry of the transaction PIN, `Transaction::sign_with_card` / `resume_with_card` execute in order on one `CardChannel`: ① PIN-free locked-identity handshake verification → ② one `VERIFY_PIN` → ③ live card capability and five-field complete `get_account` comparison → ④ individual signing against the confirmed plan and independent core verification. See [02 section 2.2](02-threat-model.md#22-transaction-authorization-and-resumption) for identity mismatch (`InvalidCardIdentity`) or a card reporting remaining retries (`SessionError::CardWrongPin { remaining }`, `CardPinRejected`). On account mismatch (`CardWalletMismatch`), immediately erase the PIN, close the channel, and reject the transaction.

**Establishment and multisig policy**

- After initial reading, for both profile creation and “temporary use only,” core uses `get_account` to obtain the xpub and fingerprint for the account path. Singlesig constructs a descriptor from these; multisig establishes a complete policy from public configuration confirmed by the user. See [Keycard section 4](protocols/keycard.md#4-android-wallet-addition-and-transaction-authorization) and [Satochip section 3](protocols/satochip.md#3-secure-channel-and-identity-confirmation) for first-use warnings on unrecorded cards.
- **Wallet policy provenance:** The device account can only be read from the backend. Restricted public multisig configuration may be imported to establish a session wallet after matching the device account and user confirmation. A PSBT cannot establish or replace wallet policy. The device account in multisig configuration must match the actual account public key, chain code, and path returned by `get_account`; matching only the master fingerprint is insufficient. Temporary configuration remains only in current session memory.
- Multisig configuration text is limited to 2,048 ASCII bytes and accepts one of three public inputs:
  1. Raw ASCII output descriptors: one checksummed `/<0;1>/*` descriptor, or checksummed `/0/*` and `/1/*` descriptors in order with identical policy (dynamic `ur:bytes` framing supported).
  2. BIP129 (BSMS 1.0) text configuration, single-frame or `ur:bytes` framed: strictly four lines. Line 1 must be `BSMS 1.0`; line 2 is a `sortedmulti` descriptor template under the constraints below (supports `/**` or `/<0;1>/*`, with optional `#checksum`); line 3 is `/0/*,/1/*` or `No path restrictions` (other custom path restrictions rejected); line 4 is the first wallet address, which must match character by character the receiving-index-`0` address core independently derives from the configuration.
  3. Structured `ur:crypto-output` (BCR-2020-010): parsed directly by `oms-core`'s built-in restricted CBOR decoder using allowlisted tags and a depth limit, then converted to the same internal policy model.
- Accept only `sh(sortedmulti(...))` (`m/45h`), `sh(wsh(sortedmulti(...)))` (`m/48h/coinh/accounth/1h`), and `wsh(sortedmulti(...))` (last component `2h`). Signers use the same network and selected account path; two to five signers with threshold one through signer count. Each signer must have a distinct public extended key, with this device matching exactly once. Reject unsorted `multi(...)`, Taproot multisig, and Miniscript. Legacy does not use an account-index level.
- A confirmed multisig signing plan binds the descriptor and local account. Independently derive the complete script with BIP67 sorting at each index. Legacy P2SH requires complete previous transactions; SegWit uses BIP143; all three wrappers allow only SIGHASH_ALL. The plan includes only owned inputs that are not finalized, have fewer valid signatures than the threshold, and have not yet been signed locally. Reject proven-owned finalized inputs; retain inputs whose ownership cannot be proven and display them as external. Relevant existing signatures must be low-S SIGHASH_ALL verifiable by policy public keys. Returned PSBTs retain original metadata and signatures. For confirmed configuration, results separately display new local-signature progress and the number of inputs meeting threshold; unverified inputs are excluded.
- Android's multisig entry offers only BIP48 native P2WSH. Without an imported descriptor, explicitly confirm the risk before every transaction scan. Core verifies that the locally derived public key is included in a standard sorted multisig script matching the UTXO, and performs applicable UTXO, amount, signing-condition, and existing-signature checks. Display all outputs as external payments; a “Suspected change · unverified” hint may be shown without changing payment classification, amount, or fee calculation. Address derivation still requires descriptor confirmation, and no descriptorless fallback is offered after import.
- If account switching is cancelled in progress, revoke authorization and wait for in-flight work to finish, then compare the original account with the actual wallet. If the account changed or cannot be checked, clean up and end the session and prompt reopening; return to account settings only if unchanged. Accept no new operations while waiting; loss of foreground conditions still starts session cleanup immediately.

**Session use and cleanup**

- With a complete descriptor, reject review if the current wallet cannot independently prove ownership of any PSBT input. Without a descriptor, reject if no input meets local signing conditions (section 3.1).
- On each signing authorization and resumption, core first reads the complete backend account using `get_account` and compares five fields, rejecting a mismatch. Immediately and deterministically erase the Rust PIN on `Export`, `Rejected`, `Closed`, cancellation, or import of the next transaction. Only when a registered card suffers a communication interruption during account recheck or signing after PIN verification does FFI report a resumable interruption (`SignState::Interrupted`) and briefly retain a recovery PIN bound to `tx_revision` (see [02 section 2.2](02-threat-model.md#22-transaction-authorization-and-resumption)).
- Exit and cleanup conditions for temporary wallets and saved profiles are in [02 section 4](02-threat-model.md#4-secret-handling-and-lifecycle) and [Page Flow](design/page-flow.md#wallet-home-and-return).

Every rule requires positive and negative tests using `TestSeedSigner` from `oms-signer-seed-testing` in `oms-core`.

### 3.4 Singlesig Account Types

Account identity includes network, script type, and account index. The initial internal account is P2WPKH. P2PKH, P2SH-P2WPKH, P2WPKH, and P2TR use BIP44/49/84/86 `m/purposeh/coinh/accounth`, respectively, with only receiving `/0/index` and change `/1/index`. Satochip 0.16 and Keycard support all four (as does the `oms-signer-seed-testing` implementation); 0.12 supports only the first three. The Rust backend provides capabilities. See [Keycard section 8](protocols/keycard.md#8-keycard-bip86-schnorr-signing) for the Keycard BIP86 Schnorr contract. Changing type or index requires rereading the backend and revoking old review, signing plans, and late results; network remains frozen for the session.

P2PKH requires complete `non_witness_utxo`, checks txid/vout, and consistency with any accompanying `witness_utxo`. Nested SegWit must check that `redeemScript` is the independently derived P2WPKH program and check the outer hash. ECDSA permits only ALL. BIP86 permits only key-path without a script tree, supports DEFAULT/ALL, and rejects script paths, annex, and other sighashes; verify the internal public key, core's independently calculated output public key, and all input UTXOs. PSBT remains v0; Schnorr is written to `tap_key_sig`, and export retains verified signatures.

`expected_public_key` in a signing item is always the derived compressed public key. BIP86 context additionally carries the output x-only public key independently calculated by core and explicitly requires a treeless TapTweak. The backend can only execute or reject; core independently verifies using the output public key before counting progress. See [Account Reading and Signing](protocols/satochip.md#4-account-reading-and-signing) for Satochip 0.16's same-tap requirements, command order, and policy rejection conditions.

Account export includes script type, complete origin, depth, parent fingerprint, and standard xpub/tpub (no SLIP-132 prefix conversion). Verify account type when importing into a watch-only wallet. See [QR Codes and Data Exchange](protocols/qr-codes.md) for encoding and [Page Flow](design/page-flow.md#3-account-export-and-multisig-configuration) for switching.

## 4. References

1. [BIP174 PSBT](https://github.com/bitcoin/bips/blob/master/bip-0174.mediawiki) / [BIP143](https://github.com/bitcoin/bips/blob/master/bip-0143.mediawiki) / [BIP32](https://github.com/bitcoin/bips/blob/master/bip-0032.mediawiki) / [BIP39](https://github.com/bitcoin/bips/blob/master/bip-0039.mediawiki) / [BIP84](https://github.com/bitcoin/bips/blob/master/bip-0084.mediawiki)
2. [Bitcoin Core: PSBT documentation](https://github.com/bitcoin/bitcoin/blob/master/doc/psbt.md) / [Output descriptor documentation](https://github.com/bitcoin/bitcoin/blob/master/doc/descriptors.md)
