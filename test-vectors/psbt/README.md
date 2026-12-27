# PSBT test vectors

> **Audience**: People implementing and reviewing `oms-core` PSBT parsing, transaction security rules, and signature merging.

All data is public test data; never send funds to these keys. See `THIRD_PARTY_NOTICES.md` at the repository root for licenses for SeedSigner and ShieldSigner data.

## Sources

| File | Source | Pinned version |
| --- | --- | --- |
| `bip174.json` | bitcoin/bips `bip-0174.mediawiki` “Test Vectors”: 20 invalid, 10 valid, 4 signer-check, and 13 role-flow PSBTs | commit `c0c5aea4`, file sha256 `f2a8e1a9…d410` |
| `bip143.json` | bitcoin/bips `bip-0143.mediawiki` “Native P2WPKH” example: unsigned transaction, script and amount for the second input, sigHash, signature, and public key | commit `c0c5aea4`, file sha256 `62bc7135…ebec` |
| `seedsigner.json` | Fixtures in SeedSigner `tests/psbt_testing_util.py` and assertions in `tests/test_psbt_parser.py` (amounts, fees, change, input amount verification, high-fee threshold table) | commit `e92c4ea6`; see JSON for sha256 of both files |
| `shieldsigner.json` | ShieldSigner `tests/psbt_suite_util.py` `VECTORS` expectation table and 72 selected files from `tests/data/psbt_test_suite/` (psbt_faker corpus) | commit `9cd8d6f0`, `psbt_suite_util.py` sha256 `d70ec116…2309`; each PSBT file's sha256 is in its entry |

`signature-behavior/` directly retains independent verification inputs, raw responses, and conclusions without copying them into new expectations. The high-S normalization branch is triggered with `equivalent-high-s.psbt` and `original-low-s.psbt`.

Directory contents and roles:

| File | Role |
| --- | --- |
| `sparrow-unsigned.psbt` | Unsigned baseline PSBT exported by Sparrow |
| `original-low-s.psbt` | Baseline signature in `partial_sigs`, low-S version |
| `one-byte-corrupted.psbt` | `original-low-s.psbt` with only one byte of R changed; DER structure and SIGHASH unchanged |
| `equivalent-high-s.psbt` | Equivalent high-S version of the same signature, replacing S with `n - S` |
| `sparrow-signed-finalized.psbt` | Sparrow's raw finalized export for the low-S input |
| `sparrow-high-s-finalized.psbt` | Export after Sparrow accepted and finalized high-S; final witness retains high-S |
| `core-original-low-s-finalized.psbt` | Core finalization output for `original-low-s.psbt` |
| `core-already-finalized-high-s.psbt` | Core finalization output for Sparrow's already-finalized high-S file |
| `signature-behavior-cases.json` | Case definitions and construction |
| `sparrow-results.json` | Raw Sparrow results for each case |
| `core-rpc-results.json` | Raw Core responses for each case |

Tests in `crates/oms-core/src/flow.rs` directly read `original-low-s.psbt`, `one-byte-corrupted.psbt`, and `equivalent-high-s.psbt`. The remaining PSBTs are retained independent verification inputs or outputs for review and are not used by automated tests.

## Signature verification vectors

`signature-behavior/` pins observations for a transaction from public test wallet `OMS Signet Integration` (fingerprint `64d6b690`, account `m/84h/1h/0h`): one 1000 sat input, 600 sat self-transfer, 330 sat change, 70 sat fee, and `SIGHASH_ALL`. Cases are defined in `signature-behavior-cases.json`; raw Sparrow and Core responses are in `sparrow-results.json` and `core-rpc-results.json`, respectively.

| Case | Input representation | Sparrow 2.5.2 | Bitcoin Core 31.1 (offline) |
| --- | --- | --- | --- |
| Original low-S | `partial_sigs` | Accepts and finalizes | `finalizepsbt` returns `complete=true` |
| One-byte corrupted signature | `partial_sigs` | Rejects with `Partial signature does not verify against provided public key` | `complete=false` |
| Equivalent high-S | `partial_sigs` | Accepts and finalizes; the re-saved final witness retains high-S | `complete=false` |
| Sparrow-finalized high-S | final witness | Already finalized | `analyzepsbt` reports `is_final=false`, `next=finalizer`, but `finalizepsbt` returns `complete=true` and retains high-S |

Conclusions and boundaries:

- Sparrow cannot independently confirm low S because it can finalize an equivalent high-S signature.
- For unfinalized PSBTs with signatures in `partial_sigs`, Core distinguishes bad signatures and high-S, returning `complete=false` for both.
- For files already containing final witness, Core's `complete=true` alone does not prove signature validity or low-S. When recovering from final witness, confirm that the transaction and public signature are unchanged before submitting to Core for finalization.
- Transaction execution remains subject to the regtest `finalizepsbt` + `testmempoolaccept` loop. These experiments were never broadcast and do not establish testnet or mainnet acceptance.

## Regeneration

```bash
R="${OMS_DEV_TOOLS:-$HOME/.local/share/oms-dev}/references"
/usr/bin/python3 test-vectors/psbt/extract.py $R/bips $R/seedsigner $R/shieldsigner
```

The script checks source file sha256 values first and exits on mismatch. It uses only the standard library and produces deterministic output (two generations were byte-for-byte identical). The BIP39 English wordlist (`bip-0039/english.txt`, also pinned by sha256) is used only to convert SeedSigner fixture mnemonics to word indices.

## Origins of expectations

- **Upstream expectations are retained as-is**: each ShieldSigner entry's `upstream` field is read directly from `VECTORS` by the script (`expect`, `reject_code`, `advisories`, amounts). Each SeedSigner entry's `upstream` field references the corresponding assertion, whose original text the script checks is present.
- **Project expectations** (`expected` field) are translated according to section 3.1 of `../../docs/en/04-interfaces.md`; differences from upstream are recorded in `difference`. Major differences:
  - Excessively distant change index (TX-17) warns rather than rejects (section 3.1 of `04`).
  - Mixed foreign inputs (XTRAS.MIXED_INPUT_TYPES) sign only this wallet's inputs and warn (section 3.1 of `04`); an all-zero fingerprint is treated as foreign, not filled in as the local fingerprint as SeedSigner does.
  - Outputs on the receive chain (`/0/*`) are displayed as external payments and marked “this wallet's address”, not counted as change (SeedSigner counts self-transfers as change).
  - Single-signature support covers BIP44/49/84/86 under section 3.4 of 04. These SeedSigner/ShieldSigner expectations were initially pinned for BIP84 P2WPKH paths; other types are verified by single-signature extensions and multisignature vectors. PSBT v2 is always rejected.
  - No timelock, RBF, or dust notices are issued. For multi-input SegWit v0 transactions with input amounts that are not cryptographically authenticated (such as `NORMAL-4_multi_input`), an `unverified_input_amounts` warning is displayed alongside the other three warning categories listed in section 3.1 of `04`. Nonzero `nLockTime` is displayed in review data.
- **SeedSigner combined PSBTs**: SeedSigner tests append output fragments to input-only fixtures at runtime (`create_output`). The script combines them the same way, writes PSBTv2 fields in the fragments (`0x03` amount, `0x04` script) into the unsigned transaction, then removes those fields. Where SeedSigner uses random amounts, it fixes 1,000,000 sat payment and 5,000 sat fee (below the 120 sat/vB warning threshold); expected amounts follow its assertion formula.
- **Mutations** (`mutations`): upstream modifies fixtures during tests. Only the modifications and upstream conclusions are recorded here; Rust tests apply the same modifications using `bitcoin` types.

## Rejection reasons and warning codes

Values of `expected.reason` and `expected.warnings` correspond one-to-one with `oms-core` `TransactionRejection` / `Warning`: `malformed`, `unsupported_version`, `v2_field_in_v0`, `missing_utxo`, `missing_full_prevtx`, `utxo_mismatch`, `amount_out_of_range`, `negative_fee`, `unsupported_sighash`, `path_outside_wallet`, `forged_claim`, `duplicate_claim`, `unexpected_script`, `nonzero_op_return`, `undisplayable_output`, `not_owned`, `conflicting_utxo_amounts`, `repeated_unverified_tx`; warnings `unverified_input_amounts`, `foreign_inputs`, `high_fee`, `high_fee_rate`, `change_index_far`.

## Scope

- The four BIP174 “Fails Signer checks” cases target P2PKH / P2SH / P2WSH inputs and are recorded only in that source group; signing rules for these scripts are separately covered by section 3.4 of 04 and multisignature vectors.
- BIP143 uses the Native P2WPKH example; P2SH-P2WPKH is covered by single-signature extension vectors and P2WSH by multisignature vectors.
- ShieldSigner multisignature vectors, remaining v2 twin vectors, and timelock notice vectors do not apply; reasons are recorded in `not_applicable` in `shieldsigner.json`.

## Restricted multisignature vectors

`multisig-core.json` (Bitcoin Core 31.1 network-disabled regtest and pinned Ian Coleman 0.5.6 bitcoinjs) and `multisig-sparrow.json` (checksummed text and first receive and change addresses actually re-exported with Sparrow 2.5.2's bundled Drongo) retain historical sources and results. Current expected verifier versions are read from `judges` in `ci/toolchain.json`. `ci/regtest-multisig.py`, `test-vectors/psbt/signet-integration/generate-m6-multi.py`, `test-vectors/psbt/signet-integration/judge-m6-result.py`, and the single-signature Core/Sparrow entry points check full versions before writing results or starting a node, and again while the node runs. The version gate normalizes trailing zeros, so manifest Core `31.1` matches tool output `31.1.0`, but rejects confusing values such as `31.10`, `131.1`, and rc/build versions. Ian Coleman 0.5.6's pinned source and path follow `../ian-coleman/sources.json` and are not migrated in this synchronization. Public test seeds are used; never use them for funds. Core vectors are generated and verified with `python3 ci/regtest-multisig.py`; generated transactions vary with the temporary chain. Rejection expectations follow BIP174, BIP67, and section 3.3 of 04; Rust tests mutate these public vectors. The Sparrow extraction entry point is `ci/sparrow-multisig/Oms70Sparrow.java`. Targeted version-gate checks do not record transaction generation, signing, finalization, or actual Sparrow verification as passed when they were not run.
