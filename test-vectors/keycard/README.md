# Keycard 4.0 protocol sources and identity anchors

> **Audience**: Implementers and independent reviewers of `oms-signer-keycard` and the desktop read-only probe

This directory pins protocol sources, official SDK / CLI versions, production / test CA anchors, and SELECT parsing, classification and Secure Channel v2 vectors for Keycard Applet 4.0 / 4.0.1. `sources.json` is the machine-readable source manifest for this directory. This project records fields, behavior and hashes only; it does not copy, translate or commit upstream code. Physical-card test results are recorded separately in issues or PRs.

## Pinned sources

| id | Project | Version | License | Purpose |
| --- | --- | --- | --- | --- |
| `applet-4.0` | keycard-tech/status-keycard | tag `4.0` (commit `c1f85d6`) | Apache-2.0 | 98-byte certificate and application version returned by SELECT; Secure Channel v2 handshake and envelope; CCM parameters |
| `applet-4.0.1` | keycard-tech/status-keycard | tag `4.0.1` (commit `37393a2`) | Apache-2.0 | SELECT length correction in that version; both versions report `0x0400` |
| `sdk-keycard-go-v4.0.2` | keycard-tech/keycard-go | tag `v4.0.2` (commit `b08c0f5`) | MPL-2.0 | Official client certificate parsing, CA anchors, v2 handshake and CCM implementation |
| `cli-keycard-cli-v4.0.1` | keycard-tech/keycard-cli | tag `v4.0.1` (commit `7c523fa`) | MPL-2.0 | Official CLI; `go.mod` pins SDK `v4.0.2` and provides test CA selection and issuance paths |

The manifest records SHA-256 per file. Before loading any fixture, `ci/keycard_fixture_sources.py` checks the commit, clean working tree, each file hash, version declarations and CA anchors. Any mismatch rejects loading rather than degrading to a warning.

## Version declarations

| Declaration | Location | Purpose |
| --- | --- | --- |
| `APPLICATION_VERSION = (short) 0x0400` | `KeycardApplet.java` in both Applet versions | Both 4.0 and 4.0.1 report `0x0400`; clients cannot distinguish them by version number |
| `module github.com/keycard-tech/keycard-go/v4` | SDK `go.mod` | Confirms the SDK's major module path matches the pinned tag |
| `github.com/keycard-tech/keycard-go/v4 v4.0.2` | CLI `go.mod` | Confirms the CLI and pinned SDK are the same combination, preventing version mismatch |

## CA anchors and production anchor conflict

A certificate is 98 bytes: a 33-byte compressed public key + CA signature `r`(32) + `s`(32) + recovery ID `v`(1). The client recovers the CA public key from the certificate using `v` and compares it with the trusted anchor, so the anchor must be pinned exactly.

- **Test anchor**: Status `confirmed`. The public keys in the documentation, CLI and SDK agree. At load time, the approved Rust `secp256k1` library derives and checks the public key from the public test scalar in the pinned CLI source.
- **Production anchor**: The conflict between the documented value and SDK default remains `conflicting`. The SDK default agrees with Status's Keycard v2 release announcement and is the sole candidate. The public-key bytes, URLs and excerpt hashes published by two official web pages are pinned in the manifest; they establish what each source published. See the [source manifest](sources.json) for the production candidate and conflicting value, and [hardware-card testing](../../docs/en/development/testing/hardware-card-testing.md#3-keycard-pinned-source-entries) for enablement conditions and read-only evidence collection.

## SELECT vectors

`select-vectors.json` pins 22 SELECT responses: 6 positive and 16 negative. Each records the complete response bytes (including `9000`), source and expectation.

- **Positive**: Samples of the same state in 4.0 and 4.0.1 (4.0 underreports the outer length by one byte; 4.0.1 is exact), an uninitialized card (no `0x81` tag, short-form length, empty key UID), LEE mode with 3 PIN attempts remaining, another issuer, and a classification example treating a synthetic anchor as a production anchor.
- **Negative**: Truncation after the version field or within the certificate, one or two extra bytes, length underreported by two bytes, duplicate version or certificate fields, unknown trailing field, invalid identity curve point, certificate length 97, key UID length 31, versions `0x0401` and `0x0300`, wrong outer tag, unrecoverable signature, and one byte less than the 4.0 tolerance.
- **Outer-length tolerance**: 4.0 `selectApplet` writes `off - lenoff - 2`, one byte less than the actual content; 4.0.1 writes `off - lenoff - 1`. The parser accepts only this one-byte underreport and requires fields to end exactly at the end of the response, so an extra byte is still rejected. Two vectors cover the two sides.

`generate-select-vectors.py` first checks the pinned source hashes, then asserts each source fact (TLV tags, `APPLICATION_VERSION`, capability bits, `CERT_LEN`, status bits and each version's length expression). An assertion failure stops generation. Certificates are real secp256k1 objects:

| Certificate | Signer | Purpose |
| --- | --- | --- |
| `test_ca` | Pinned CLI test CA private key `loadIdentTestCAKey` | Real test anchor; recovered CA public key is `02587722…0743` |
| `synthetic_issuer` | Test-only private key derived from a public label | Classification of another issuer |
| `synthetic_production_stand_in` | Test-only private key derived from a public label | Injects this public key as a “production anchor” only to verify classification; not a real production anchor |
| `invalid_identity_point` | — | Identity public key is not on the curve |

Signatures use RFC 6979 deterministic nonces; two generations are byte-identical. Two independent checks also verify signatures: `openssl dgst -sha256 -verify` verifies each during generation, and tests use the approved Rust `secp256k1` library to recover the CA public key from the certificate and require it to match the pinned anchor. To reproduce:

```bash
sh ci/fetch-keycard-upstream.sh
python3 test-vectors/keycard/generate-select-vectors.py [--cache-dir DIR] [output-file]
```

These vectors cover only SELECT parsing and classification, not handshake, PIN or account reading, and contain no physical-card results.

## v2 vectors

`v2-vectors.json` was generated with Go 1.27.1 in the pinned keycard-go v4.0.2 module; its SHA-256 is `5639ca188ae98755e55be96013db6cd4b2b0b9dd2dc2f65e791a280083bacda7`. The generator calls the SDK's ECDH, HKDF, CCM and APDU serialization implementations and signs with the module-pinned go-ethereum v1.10.26. Keys are public synthetic fixtures; handshake signatures cover both high S and low S, and application status bytes follow the pinned Applet layout. `SecureChannelV2.java` has the same hash in Applet 4.0 and 4.0.1.

```bash
sh ci/fetch-keycard-upstream.sh
root=$PWD
(cd build/upstream-src/keycard/keycard-go-v4.0.2 &&
  go run -mod=readonly "$root/test-vectors/keycard/generate-v2-vectors.go") > /tmp/oms-keycard-v2-vectors.json
cmp /tmp/oms-keycard-v2-vectors.json test-vectors/keycard/v2-vectors.json
```

Pinned values check handshake signatures, keys in both directions, two consecutive requests and responses, an authenticated inner rejection and the last usable counter value. Software tests use the original vectors and bytewise mutations to cover wrong signatures, bad tags, replay, outer rejection, a response without a corresponding request, duplicate in-flight exchanges, counter exhaustion and transport failure; these negative cases do not replace physical-card testing.

## Account and authorization vectors

`account-vectors.json` pins command shapes for authorization and account reading: complete inner APDUs for `VERIFY PIN` and three `EXPORT KEY` commands (including path encoding for `m/0h/1`), template lengths, and `P2 = 0x00` (private-key export), which is never sent. The generator asserts instruction numbers, P1/P2, six-digit PIN length, key template tags and the Applet expression rejecting the extended master key against pinned Applet 4.0 and keycard-go v4.0.2; an assertion failure stops generation.

- **Synthetic test PIN**: `246810` is only for scripted cards, is not a real card PIN and must not be used as one.
- **External basis for account fields**: `bip32-vector1` in the [official BIP32 test vectors](../bip/bip32.json). The scripted test card returns the vector's public key and chain code for the path, and the backend assembles `AccountInfo`. Assertions require master fingerprint `3442193e`, parent fingerprint `5c1bd648`, account public key and chain code to match the vector's `m/0h/1` xpub fields. The vector supplies card arithmetic; the backend only computes fingerprints and assembles fields.
- **Export shape**: Applet 4.0 `EXPORT KEY` returns a 65-byte uncompressed public key (`0x04 || X || Y`), a 69-byte public export template and a 103-byte extended export template; the backend compresses the key to 33 bytes.
- **Signature shape**: The same manifest's `sign` section pins `SIGN` `00 C0 01 00`, the 32-byte hash + path layout, `A0 81` template, 65-byte uncompressed derived public key, DER without a sighash byte and the card's 10-level path limit. `never_sent` records values not sent for account reading; Schnorr signing has separate vectors.
- **Covered behavior**: Zero PINs for an untrusted card or bad handshake, PIN sent only once, authenticated remaining-attempt count after a wrong PIN, no resend after a post-PIN timeout, channel closure on failure, no command for an empty path, and no private-key export or master chain code sent.

To reproduce:

```bash
sh ci/fetch-keycard-upstream.sh
python3 test-vectors/keycard/generate-account-vectors.py [--cache-dir DIR] [output-file]
```

See [hardware-card testing section 3](../../docs/en/development/testing/hardware-card-testing.md#authorization-and-account-reading) for physical-card account comparison and [desktop physical cards and independent verification](../../docs/en/development/testing/evidence.md#4-desktop-physical-cards-and-independent-verification) for observed results.

## Fetching and verification

```bash
sh ci/fetch-keycard-upstream.sh
```

The script fetches four pinned commits to `build/upstream-src/keycard/` (configurable with `OMS_UPSTREAM_SRC_DIR`) and runs the same checks. The cache is rebuildable, ignored, not committed and not included in `check-all`. To run only offline positive and negative cases (no network or cache required):

```bash
python3 ci/test-keycard-fixture-sources.py
```

## Boundaries

- Synthetic vectors in this directory do not establish physical-card, optical or security-audit results.
- Changes to sources, new protocol facts or anchor changes require approval under [the source approval rules](../../docs/en/05-development-principles.md#21-source-approval-for-dependencies-and-test-vectors), with corresponding updates to `sources.json`, section 6.1 of `docs/en/03-architecture.md` and the lockfile.
- Upstream licenses are Apache-2.0 / MPL-2.0: read or run as tools only; do not copy or translate code line by line.

## Self-flashed identity write vectors

The certificate and two APDUs in `init-vectors.json` are generated by the pinned keycard-go v4.0.2 certificate and APDU implementations. Both private keys are public test-only values, not for production. The generator checks pinned sources, hashes, and both Applet versions' identity gates, empty identity responses and write lengths before running the official SDK. The vectors check bytes and signature formats; scripted cards cover rejection, card removal, cancellation and read-only recovery, not physical NFC.

```bash
python3 test-vectors/keycard/generate-init-vectors.py /tmp/oms-keycard-init-vectors.json
cmp /tmp/oms-keycard-init-vectors.json test-vectors/keycard/init-vectors.json
```

## BIP86 Schnorr vectors

`schnorr-vectors.json` pins the command shape, response envelope and official account / signature expectations required for BIP86 signing. The generator first checks pinned Applet 4.0 / 4.0.1 `SIGN_P1_DERIVE`, `SIGN_BIP340_SCHNORR`, the `hash(32) ‖ tweak(32) ‖ path` layout, BIP340 private-key normalization (even Y) and the `88 40` response envelope; it then checks keycard-go v4.0.2 `SignBIP341Schnorr`, the 32→64-byte padding in `SignWithPathAndAlgo` and `p1 = source | P1SignDerive`. An assertion failure stops generation.

- **BIP86**: Official test-vector mnemonic and internal and output keys for the first address `m/86h/0h/0h/0/0`; the seed is independently computed with Python `hashlib.pbkdf2_hmac`.
- **BIP341**: Internal key, tweak, sighash, 64-byte signature and output key from the official key-path vector; the signature's appended sighash byte is recorded separately.
- **Response**: `A0 81 <len> 80 <65-byte uncompressed internal public key> 88 40 <R‖S>`. `80` is the untweaked derived public key; `88` is the Applet's envelope for the 64-byte BIP340 signature.
- **Rust tests**: The approved bitcoin library derives the internal key from the seed and checks the official BIP86 output key; secp256k1 verifies the official BIP341 signature. A scripted card uses the same vector to cover odd / even internal public keys, a single signature, wrong tweak, wrong output key, bad signature and no progress advancement.

```bash
python3 test-vectors/keycard/generate-schnorr-vectors.py /tmp/oms-keycard-schnorr-vectors.json
cmp /tmp/oms-keycard-schnorr-vectors.json test-vectors/keycard/schnorr-vectors.json
```

The vectors check only commands, responses and cryptographic expectations; they do not establish physical-card signing or Android entry-point results.

## On-card entropy vectors

`challenge-vectors.json` pins the `GET CHALLENGE` inner command shape `80 84 20 00 00`, valid P1 range 1–245, rejection status word `0x6A86` for zero and excessive lengths, and source facts from both Applet versions and the official SDK. The generator first checks pinned Applet 4.0 / 4.0.1 `INS_GET_CHALLENGE`, P1 reading and upper-bound checking in `getChallenge`, the `crypto.random.generateData` call, the `secureChannel.respond(apdu, len, SW_NO_ERROR)` response envelope, and the fact that the uninitialized branch in `processSecured` also allows this command. It then checks keycard-go v4.0.2 `NewCommandGetChallenge` and `GetChallenge`; an assertion failure stops generation.

- **No PIN required**: The Applet permits this command in the `pin == null` branch too; entropy collection is independent of credentials. The vector pins only this source fact and does not prove physical-card behavior.
- **Response authentication**: On-card random bytes return inside Secure Channel v2 ciphertext with a CCM tag; the command itself contains no host-supplied random input.
- **Rust tests**: A scripted card returns 32 bytes in this shape and covers length mismatch, status-word rejection and entropy collection without PIN verification. The resulting mixed 24 words match the fixed inputs in the [entropy mixing vector](../bip/card-entropy-mix.json).

```bash
python3 test-vectors/keycard/generate-challenge-vectors.py /tmp/oms-keycard-challenge-vectors.json
cmp /tmp/oms-keycard-challenge-vectors.json test-vectors/keycard/challenge-vectors.json
```

The vectors check only command shape and source facts; they do not establish on-card randomness quality or physical-card results.

## Wallet write vectors

`wallet-vectors.json` pins the BIP39 seed, BIP84 account and representative child public key, and `LOAD KEY` command shape. The generator first checks pinned Applet 4.0 / 4.0.1 `INS_LOAD_KEY`, `LOAD_KEY_P1_SEED`, `CHAIN_CODE_SIZE`, `KEY_UID_LENGTH`, `BIP39_SEED_SIZE`, seed length range, the `pin.isValidated()` precondition and the 32-byte key UID returned by `LOAD KEY`. It then checks keycard-go v4.0.2 `LoadSeed` and constants; an assertion failure stops generation.

- **Seed**: Computed with Python `hashlib.pbkdf2_hmac("sha512", mnemonic, "mnemonic", 2048, 64)`, independently of Rust product code.
- **Account expectations**: `root_zpub`, `account_zpub` and the first receiving public key from the official BIP84 test vector. The generator validates base58check and decodes the public key and chain code, and converts the account zpub to standard xpub text for FFI checks.
- **Key UID**: SHA-256 of the master public key, used to check that the `LOAD KEY` response matches the master public key subsequently reported by the card.
- **Rust tests**: The approved bitcoin library derives the master key and `m/84h/0h/0h` from the seed and checks each against the vector. A scripted card returns exports using the same vector, covering a single write, zero `LOAD KEY` commands for a loaded wallet or wrong card, readback mismatch, and read-only checking after card removal.

```bash
python3 test-vectors/keycard/generate-wallet-vectors.py /tmp/oms-keycard-wallet-vectors.json
cmp /tmp/oms-keycard-wallet-vectors.json test-vectors/keycard/wallet-vectors.json
```

The vectors check only bytes, command shape and account assembly; they do not establish physical-card write or NFC results.

## PIN / PUK INIT vectors

`credentials-vectors.json` pins the INIT payload `PIN(6) || PUK(12)`, the first six PUK digits (the default duress PIN when the Applet is not explicitly given one), default retry counts and two rejection status words. The generator first checks pinned Applet 4.0 / 4.0.1 `PIN_LENGTH`, `PUK_LENGTH`, default counts, payload length checks and `altPinOff = OFFSET_CDATA + PIN_LENGTH`, then checks the order in keycard-go v4.0.2 `buildInitData` and empty shared secret in `InitV2`; an assertion failure stops generation.

```bash
python3 test-vectors/keycard/generate-credential-vectors.py /tmp/oms-keycard-credential-vectors.json
cmp /tmp/oms-keycard-credential-vectors.json test-vectors/keycard/credentials-vectors.json
```

The vectors check only bytes and defaults. Rust scripted-card tests cover zero credentials for an unregistered or wrong card, a single INIT, read-only checking after an unknown result, remaining attempts and lockout, and redrawing when PUK and PIN conflict; they do not replace physical-card testing.

The wallet key UID is computed by converting the BIP84 root public key to 65-byte uncompressed format with OpenSSL and then applying SHA-256.

## Factory reset vectors

`reset-vectors.json` pins Keycard 4.0 / 4.0.1 `FACTORY RESET`: plaintext command `80 FD AA 55` (no Lc or Le), P1 / P2 magic values, capability bit `0x10`, identity gate `6985`, `6A86` for wrong P1 / P2, and the exclusion of the identity certificate and private key from clearing. The generator checks `sources.json` hashes, then asserts both Applet versions' instruction number, magic values, capability bit, identity gate in `process`, items cleared by `factoryReset` and that it does not touch `idCert`, and the secure-channel dependency of `shouldRespond`. It also checks keycard-go v4.0.2 CLA `0x80`, command shape, omission of Lc for empty data, plaintext transmission and IdentApplet AID. An assertion failure stops generation.

```bash
python3 test-vectors/keycard/generate-reset-vectors.py /tmp/oms-keycard-reset-vectors.json
cmp /tmp/oms-keycard-reset-vectors.json test-vectors/keycard/reset-vectors.json
```

Rust scripted-card tests use the same vector to cover identification branches, absent reset capability, confirmation rejection, bad handshake, a single transmission, read-only checking after a lost response, and no resend after cancellation. The vectors check only command and status facts; they do not establish physical-card erasure or NFC results.

## Change PIN and PUK unblock vectors

`pin-manage-vectors.json` pins the Keycard 4.0 / 4.0.1 command shapes for `CHANGE PIN` (`80 21 00 00 06 <6-byte new PIN>`) and `UNBLOCK PIN` (`80 22 00 00 12 <12-byte PUK || 6-byte new PIN>`), prerequisite states (`CHANGE PIN` requires prior `VERIFY PIN`; `UNBLOCK PIN` requires zero PIN attempts remaining), status-word mappings (`0x63CX` for PUK attempts remaining, `0x6983`, `0x6985`, `0x6A80`, `0x6A86`), and the rule preventing the new PIN from conflicting with the first six PUK digits (the default duress PIN). The generator first checks `sources.json` hashes and both versions' `KeycardApplet.java` and `keycard-go` source; an assertion failure stops generation.

```bash
python3 test-vectors/keycard/generate-pin-manage-vectors.py /tmp/oms-keycard-pin-manage-vectors.json
cmp /tmp/oms-keycard-pin-manage-vectors.json test-vectors/keycard/pin-manage-vectors.json
```

The vectors check only command shapes and source facts; they do not replace physical NFC or physical-card change / unblock results.
