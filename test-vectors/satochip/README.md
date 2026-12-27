# Satochip protocol references and parser tests

> **Audience**: Implementers and independent reviewers of `oms-signer-satochip` and `oms-pcsc`

This directory pins the sources for Satochip protocol `0.12` / Applet `0.5`, matching the read-only status of the dedicated test card, and records public protocol facts executable by parser tests. The root `sources.json` records exact commits, tags, paths, hashes and licenses. `v0.16/sources.json` is a separate profile and must not be mixed with the root manifest or cache. This project records fields and behavior only; it does not copy or translate upstream implementation code. Applet commit `048d789af6581d0391a1581358f28db0c4915230`, pinned in earlier development preparation documents, declares protocol `0.16` / Applet `0.1` and cannot establish the wire format for this test card.

`protocol-facts.json` contains field order, length constraints, outer status words (SW), first-use identity bootstrapping and channel binding, account derivation responses, status configuration and signing command shapes. `crypto-vectors.json` contains synthetic handshake, ECDH, KDF, ordinary request, first PIN request and response expectations independently generated or checked with OpenSSL 3.6.3 and the CPython standard library. Its PIN bytes and private keys are public unit-test data and must never be used for a real secure channel. `signer-vectors.json` contains synthetic Authentikey, status, derivation and signature responses generated with OpenSSL 3.6.3 and the CPython standard library. It verifies only parsing, identity binding, command order and return-value mapping; it does not represent real BIP32 derivation or physical-card results, and does not contain the private keys used to generate those signatures. These files are not sources of production keys or fixed secure-channel keys. Since card responses have no MAC, arbitrary ciphertext tampering cannot be assumed detectable. Real random channels never reuse test values.

OpenSSL `3.6.3` in the committed vectors is a historical provenance fact recorded at generation. Rerunning the two generators reads and records the actual `openssl version`, but this batch does not reject a different exact OpenSSL version. Re-encryption of approved responses and existing independent signature verification remain safeguards before generation.

Security boundary: the matching card version authenticates only client-to-card secure-channel requests with HMAC-SHA1; encrypted card responses have no MAC. Do not describe this as mutual authentication or response integrity protection. The 0.12 Applet requires PIN verification before directly reading the Authentikey. The mobile product does not use that path (section 5 of `docs/en/02-threat-model.md`): on the first tap it sends no PIN and recovers a unique Authentikey from signatures on two consecutive handshakes in the same connection. After the user confirms and pins it, the second tap verifies a new handshake against the pinned Authentikey before sending the PIN. Recovery proves only that the peer possesses the identity private key, not the card's authenticity or provenance. The desktop CLI and hardware tests may still verify the PIN first, read the Authentikey and then verify the handshake; the peer is unauthenticated during the first PIN request, so an active man-in-the-middle could read or alter the PIN. The BIP32 wallet master fingerprint is separately checked by core and cannot replace card identity (see the [Satochip protocol](../../docs/en/protocols/satochip.md)). Signatures in handshake and derivation fields are verified against the pinned source format; invalid or truncated data, inconsistent lengths, abnormal padding and non-success SW must fail closed. GET STATUS and outer SW are unauthenticated and may only serve as rejection or prompt signals. `oms-core` still independently verifies every transaction signature against the expected public key.

`protocol-facts.json` is the current machine-readable contract for fields, SW and supported formats. Changes to protocol compatibility must update the source manifest and be approved under [the source approval rules](../../docs/en/05-development-principles.md#21-source-approval-for-dependencies-and-test-vectors).

`m7-init-vectors.json` pins initialization commands, status, identity responses, the `0x9A` (`challenge_response_pki`) on-card random challenge-response and error branches. `generate-m7-vectors.py` reads `project`, `path` and `sha256` from the corresponding root `sources.json`, verifies the hashes of Applet and pysatochip (tag `v0.12.6`, including `CardConnector.py` and `CardDataParser.py`) source files, then runs the manifest-pinned pysatochip encoding functions through a test double to capture public SETUP / IMPORT / `0x9A` APDUs. It uses OpenSSL deterministic ECDSA to generate synthetic test signatures over `"Challenge:" || card_random32 || host_challenge32`; a hash mismatch is rejected before sending or output. The valid identity response reuses an approved synthetic OpenSSL example. `wrong_authentikey_x_length` supplies a 31-byte zero coordinate and zero tail satisfying the parser's 44-byte minimum, triggering length rejection before signature parsing. Other status and SW values come from the pinned Applet source; additional client rejection rules are marked separately from actual card rejections. All PINs, seeds and keys in the examples are public test data. To reproduce:

Run from the repository root. Set `CARD_EDGE` and `CARD_CONNECTOR` to the pinned versions of `CardEdge.java` and `CardConnector.py`, respectively. `CardDataParser.py` must be in the same directory as `CardConnector.py`. The example writes to `build/`; omitting the third argument overwrites this directory's `m7-init-vectors.json`.

```bash
mkdir -p build/satochip &&
python3 test-vectors/satochip/generate-m7-vectors.py "${CARD_EDGE:?Set CARD_EDGE}" "${CARD_CONNECTOR:?Set CARD_CONNECTOR}" build/satochip/m7-init-vectors.json
```

`m7-two-stage.json` pins the positive and negative behavior contract for the unified session flow confirmed by the responsible maintainer (the historical filename is retained), for Rust unit tests. This contract comes from project requirements, not an independent protocol or physical-card oracle. Command bytes still come from `m7-init-vectors.json`; changes require approval under section 2.1 of 05.

These are not simulator or physical-card execution results. Identity recovered from the first handshake does not establish card provenance; see the [Satochip protocol](../../docs/en/protocols/satochip.md) and [security requirements before using real assets](../../docs/en/02-threat-model.md#before-using-real-assets) for the source basis and untested scope of two-handshake identity recovery.

The committed `first-use-vectors.json` was generated by `generate-first-use-vectors.py` in this directory using OpenSSL 3.6.3 at the time. A current rerun records the actual tool version: it first re-encrypts the approved root account, Authentikey, input public key and signature responses in `signer-vectors.json` and requires byte-for-byte equality, then outputs account-read and signature-response ciphertext according to the first-channel counter layout, plus a negative example with a valid self-signed Authentikey that did not sign the handshake (its private key is discarded after generation). Rerunning generates a new key for the negative example; tests read only the committed file.

`v012-identity-recovery.json` pins positive and negative examples for first-tap identity recovery in 0.12: the first handshake of one synthetic card, second handshakes with low S and high S, and a handshake from another card. Two cases must yield a unique Authentikey; three cases (including replaying the same response and switching cards) must yield no result. `generate-v012-identity-recovery.py` independently computes these using OpenSSL deterministic ECDSA and the Python standard library without running project Rust code; two runs are byte-identical. Rust and Android JVM tests read the same file. This is not a simulator or physical-card result. To reproduce:

```bash
python3 test-vectors/satochip/generate-v012-identity-recovery.py
```

`m7-readback.json` pins derivation responses for the account, parent path and `/0/0` corresponding to a public backup, and a synthetic identity response returned by IMPORT. `generate-m7-readback.py` uses the embedded bitcoinjs in hash-pinned Ian Coleman 0.5.6 and Python standard-library PBKDF2; the signer is a test-only Authentikey consistent with the existing handshake. Account and child public keys must match the contracts in `m7-init-vectors.json` and `m7-two-stage.json`. The generator does not run project Rust code. It verifies the test double's readback contract, not execution by a real Applet or card. To reproduce, set `OMS_DEV_TOOLS` to an existing development tools directory and run:

```bash
python3 test-vectors/satochip/generate-m7-readback.py [output-file]
```

`factory-reset.json` pins the public factory-reset protocol and the client contract in [Satochip section 8](../../docs/en/protocols/satochip.md#8-factory-reset), using Applet c3baeb6b from sources.json. Simulator verification of the real Applet is covered by `ci/satochip-sim/`; results are written only to test output and do not replace physical NFC or card testing.

`m7-readback-mainnet.json` independently computes the mainnet `m/84h/0h/0h` account xpub, parent node and `/0/0` child public key using the same public backup, pinned Coleman hash and synthetic protocol sources. Reproduce with `python3 test-vectors/satochip/generate-m7-readback.py --mainnet [output-file]`; this does not change the original Signet output. Rust tests check matching mainnet readback and the actual requested path; replacing the account and child public key respectively with valid but different Signet derivation responses must be rejected while retaining the unknown-result state. This vector is not mainnet physical-card or NFC acceptance.

## 0.16 profile

Existing root vectors continue to describe only 0.12 / 0.5; their expected values are neither moved nor rewritten. 0.16 / 0.1 uses the separate `v0.16/` directory: `sources.json` pins commits, file hashes and licenses for Applet `048d789` and pysatochip 0.18.5 `49d1100`. Sources are not committed; `ci/fetch-satochip-upstream.sh` fetches them into the ignored `build/upstream-src/` (or `OMS_UPSTREAM_SRC_DIR`) and verifies each hash. See [hardware-card testing section 2](../../docs/en/development/testing/hardware-card-testing.md#2-satochip-dual-version-acceptance-entries) for manual fetch and verification commands.

0.16 consumers select the cache using the profile's `cache_subdir` and verify the Git commit and each declared file path and hash against the manifest. `tag` is the source tag recorded in the manifest; a local Git tag is not an additional acceptance criterion. There is no fallback to the 0.12 `PYTHONPATH` or use of the 0.12 cache as a 0.16 source.

`v0.16/generate-v016-vectors.py` verifies the cache commit and hashes first, then outputs four files in one run; two runs are byte-identical:

| File | Contents |
| --- | --- |
| `protocol-facts.json` | Positive and negative 18-byte status examples, version detection, positive and negative handshake-tail examples, envelope rules, `GET_RANDOM` / `0xFD` / deprecated commands and SW context. `client_rule` marks additional client rejection; `negative_injection` marks injected unexpected SW. |
| `signer-vectors.json` | Handshakes, session keys, counter-ordered requests and encrypted responses, account and signature responses for three synthetic secure channels (first tap, resuming with the same card, and a foreign card), including high S and normalized results and a signature from the wrong key. |
| `init-vectors.json` | SETUP / IMPORT APDUs captured from the pinned pysatochip 0.18.5 encoder, first-stage counter layout, successful and length/padding-error `GET_RANDOM` responses, on-card randomness result branches, and the first-stage state-machine contract in [Satochip sections 5 and 6](../../docs/en/protocols/satochip.md#5-initialization-and-card-writing). |
| `factory-reset.json` | Identification for single-tap reset, pinned-identity handshake, wrapped `B0 FD AA 55` (from `card_reset_factory_v3`) and readback in the same tap, plus negative scripts for card removal, identity mismatch, nonempty response and readback still showing setup. |

Synthetic keys are derived from public labels using SHA-256; private scalars are not written to the files. Signatures use OpenSSL deterministic ECDSA (RFC 6979) and are individually reverified; envelopes use OpenSSL AES-128-CBC and CPython HMAC-SHA1. Generation records the actual OpenSSL version and requires support for these commands, but adds no exact-version gate. Session-key fields are marked `test_only` and are only for parsing and counter unit tests. Card responses still have no MAC. These files are not simulator or physical-card results; `GET_RANDOM` has no pysatochip wrapper, so its facts come only from the pinned Applet source and simulator. To reproduce:

```bash
sh ci/fetch-satochip-upstream.sh
python3 test-vectors/satochip/v0.16/generate-v016-vectors.py [output-directory]
```

The reference runtime can check sources without touching a card:

```bash
PYTHONDONTWRITEBYTECODE=1 python3 ci/satochip-reference.py --profile 0.12 --check-runtime
PYTHONDONTWRITEBYTECODE=1 python3 ci/satochip-reference.py --profile 0.16 --check-runtime
```

The 0.12 command requires `PYTHONPATH` to point to sources matching the root `sources.json`. The 0.16 command selects the cache using `OMS_UPSTREAM_SRC_DIR` and `cache_subdir` in `v0.16/sources.json`. Both profiles reject mismatched commits, paths or hashes; 0.12 and 0.16 profiles must not be mixed. `--check-runtime` neither imports the reference library nor accesses a card.

`change-pin-vectors.json` pins the `CHANGE_PIN` command shared by Satochip 0.12 and 0.16 (`B0 44 00 00`, payload `[old_len(1) || old_pin || new_len(1) || new_pin]`, PIN length 4–16 bytes, successful outer `0x9000` with empty response body, and status-word mappings for `0x63CX` / `0x9C02` / `0x9C0C` / `0x9C04` / `0x9C0F` / `0x9C10`). `generate-change-pin-vectors.py` first verifies the pinned source hashes for 0.12 (`sources.json`) and 0.16 (`v0.16/sources.json`) separately, then captures actual encoded bytes from pinned `pysatochip` `CardConnector.card_change_PIN` and cross-checks both Applet versions' sources. A hash mismatch stops generation.

```bash
python3 test-vectors/satochip/generate-change-pin-vectors.py
```

For minimal 0.16 simulator runtime verification, see `sh ci/satochip-sim/build-v016.sh`; for full dual-version acceptance, see [hardware-card testing section 2](../../docs/en/development/testing/hardware-card-testing.md#2-satochip-dual-version-acceptance-entries).
