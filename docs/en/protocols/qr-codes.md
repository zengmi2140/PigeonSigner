<!-- source-sha256: c88bf2dc46938dde10a8a6ac1b6d8efb022534a48c56108aeb1925d9f40708e1 -->

# Pigeon Signer: QR Codes and Data Exchange

> **Audience**: Developers, agents, and auditors implementing or reviewing QR scanning, animated frame encoding, and account, multisig, and PSBT data exchange.

This document specifies external data formats, QR encoding, and scanning resource limits. See [04 Interfaces and Specifications](../04-interfaces.md) for transaction validation and wallet policy, and [02](../02-threat-model.md) for the security boundary around secret input and the prohibition on scanning seed QR codes.

## 1. External Format Conventions

| Format | Requirement | Specification / baseline |
| --- | --- | --- |
| PSBT | v0 (BIP174); ECDSA output `partial_sigs` are DER + `0x01` (SIGHASH_ALL), low-S; BIP86 output `tap_key_sig` is 64 bytes for DEFAULT or 65 bytes with `0x01` appended for ALL | Official BIP174 test vectors |
| Test network | Signet (the product test network). Automated end-to-end tests also use regtest (see [Testing and Acceptance](../development/testing.md)); regtest appears only in `oms-cli` and tests and is not offered by the app | — |

## 2. QR Formats

Within the existing SeedSigner base subset, scanning and display formats match the pinned SeedSigner commit `e92c4ea60d36dec8a2dec978bac1100e3dbe5892` (sources and digests: [PSBT](../../../test-vectors/psbt/README.md) and [QR vectors](../../../test-vectors/qr/README.md)), using its `models/decode_qr.py`, `models/encode_qr.py`, and `views/psbt_views.py` as a baseline and extending it according to BIP129 / BCR-2020-010 for BlueWallet / Nunchuk interoperability:

| Purpose | Direction | Format | Specification / baseline |
| --- | --- | --- | --- |
| Unsigned PSBT | Scan | UR `crypto-psbt` or `bytes` (animated fountain code or single frame; `unwrap_cbor` byte strings support raw `psbt\xff` and Base64 `cHNidP...`); BBQr (file type `P`, encoding `2` / `H` / `Z`); Specter `pMofN` framed base64; single-frame base64; single-frame Base43 (Electrum). Identify the type from the first frame; abort if the type or UR type changes during assembly | BCR-2020-005 / 006; BBQr specification; SeedSigner test vectors |
| Signed PSBT | Display | Uppercase UR `crypto-psbt`, animated fountain code. Single-signature output retains the unsigned transaction and verified signature fields. Multisig retains the original PSBT and writes this signer's verified partial signatures for the watch-only wallet to merge | BCR-2020-006; Sparrow testing |
| Account export | Display | Single-frame static text `[fingerprint/derivation path]xpub` by default (no SLIP-132 prefix conversion); alternative UR `crypto-account` (emits `pkh`, `sh(wpkh)`, `wpkh`, `tr`, or the corresponding `sh(cosigner)`/`sh(wsh(cosigner))`/`wsh(cosigner)` single-party output descriptor for the current type, with `use_info` on testnet) | BCR-2020-015; Sparrow testing |
| Multisig configuration | Scan | Single-frame ASCII text, UR `bytes` fragment wrapper, or structured UR `crypto-output` (supports checksummed raw descriptors, BIP129 BSMS 1.0 four-line configurations, and BCR-2020-010 output descriptor CBOR trees under the constraints in [04 section 3.3](../04-interfaces.md#33-current-wallet)); apply the scanning resource limits in [section 3](#3-scanning-boundaries-and-resource-budget) | BIP129; BCR-2020-010; Sparrow / Core |
| Universal scan recognition | Scan | `oms-core::UniversalScanner` and FFI `QrSession::new_universal` share a budget to identify single- and multi-frame PSBTs, mainnet / `Signet` addresses and BIP21 URIs (rejecting Regtest), and multisig configurations with automatic network detection (`inspect_multisig_auto` / `inspect_multisig_any_network`) | BIP174; BIP21; BIP129 |
| Receive address verification | Scan | Single-frame address text or `bitcoin:` URI. The dedicated address entry passes decoded bytes to Rust for parsing; the page receives only a normalized address or fixed error message. Neither URI query parameters nor invalid raw scan text enter page state. A valid but unmatched address may be displayed for the user to compare. | BIP21 |
| Signed transaction frame density | Display | Low / medium / high, with UR fragment lengths of 10 / 30 / 120 bytes respectively | SeedSigner `encode_qr.py` |

SeedSigner formats unrelated to current functionality are not implemented: settings QR codes, message signing, legacy Specter xpub framing, and SeedQR / CompactSeedQR (the phone camera never scans seed QR codes).

## 3. Scanning Boundaries and Resource Budget

One scan addresses one source, and the first frame locks the format. Abort on conflicts in message identity, headers, or the contents of a previously received fragment with the same sequence number. Changing transactions requires restarting and clearing the cache. UR checks message identity. BBQr and Specter have no unique message identifier and cannot guarantee detection of every mixture from different sources with matching headers and non-overlapping fragment numbers. Matching headers must not be treated as proof of the same transaction. Freeze the assembled payload and submit it to core review and user confirmation; scanning instructions and test records must accurately describe protocol limitations.

| Resource | Limit |
| --- | --- |
| Single-frame public text, measured in UTF-8 bytes | 16 KiB |
| Complete public payload and BBQr decompressed output | 4 MiB |
| Specter fragments | 4096 |
| BBQr fragments | 1295 (two base36 digits) |
| Cumulative cached encoded fragments | 8 MiB |
| UR source fragments and deduplicated frame records | 4096 each |
| Time without new progress | 60 seconds |
| Total duration of one scan | 5 minutes |

Core manages budgets and time and passes limits to the codec. The codec enforces them before and during library calls, allocation, caching, and decompression. Before passing UR to Hummingbird, check declared length, fragment count, and individual fragment length; do not wait until after the library allocates to check the final result. Duplicate frames do not refresh the no-progress timer. On a limit, timeout, or conflict, stop receiving and allow a restart; callbacks from an old scan generation must not enter the new cache. Resource limits are not a promise of optical support; measured results establish the stable range.

## 4. Animated QR Parameters

Account URs use fixed 30-byte fragments at 250 ms intervals. Signed transactions default to medium density and standard speed, with slow (500 ms), standard (250 ms), and fast (150 ms) options, and support pause and resume. Rebuild the encoder when density changes. Preserve the entire quiet zone and scale by integer pixels; see the [UI Design Specification](../design/ui-guidelines.md#8-bitcoin-and-hardware-card-interactions) for code size, margins, and control layout.

## 5. References

1. [Blockchain Commons UR Specification (BCR-2020-005)](https://github.com/BlockchainCommons/Research/blob/master/papers/bcr-2020-005-ur.md)
2. [SeedQR Specification](https://github.com/SeedSigner/seedsigner/blob/dev/docs/seed_qr/README.md) / [ShieldSigner's QR format description](https://3rditeration.github.io/seedsigner/qr_formats.html)
