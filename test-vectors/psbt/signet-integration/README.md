# End-to-end Signet test fixtures for desktop wallets

> **Audience**: Owners and developers reviewing the public Signet integration fixtures.

Sparrow 2.5.2 constructed these inputs using the existing 1000 sat UTXO of `OMS Signet Integration`. The owner authorized the wallet seed as a public test fixture; word indices are only in `oms-signer-seed-testing`. This directory contains only public accounts, transactions, signatures, and verification records.

## Sources and expectations

- Sparrow UI account fingerprint `64d6b690`, BIP84 path `m/84h/1h/0h`; the account tpub is compared in a CLI unit test.
- One 1000 sat input, 600 sat paid to this wallet's receive index 1, 300 sat returned to change index 0, 100 sat fee, SIGHASH_ALL.
- Transaction ID `3910e719639eeb5eff85dc9ca397d0c9f702c4ddf17eee4c49a7c24cd86c148e`.
- Raw Sparrow export `sparrow-unsigned.psbt`; CLI output `oms-signed.psbt` contains signatures only.
- `core-combined.psbt` is the unfinalized PSBT after Core combines the two, retaining partial_sigs; it is the input for the single-file signature check. Raw Core decode, analysis, and finalization responses are in `core-results.json`; `core-finalized.psbt` is retained only as a result.
- After merging, the read-only watch wallet showed signing progress of 1 and View Final Transaction/Broadcast Transaction; the final transaction contained witness data. This UI observation is recorded in `sparrow-results.json`. Screenshots and UI records are not committed, per [testing and acceptance](../../../docs/en/development/testing.md). Neither Broadcast nor the watch wallet's Sign was clicked.
- `sparrow-final.hex` was extracted from the final raw transaction in that UI and matches Core's final raw transaction byte for byte, with an actual size of 141 vB. `sparrow-results.json` records an operation summary and SHA256 of committed files.

## Review

Load the environment `. ~/.config/oms-dev/env.sh` before all cargo commands.

```sh
cargo run --locked -p oms-cli -- account --path m/84h/1h/0h --network signet --integration-test-seed
cargo run --locked -p oms-cli -- sign --psbt test-vectors/psbt/signet-integration/sparrow-unsigned.psbt --out /tmp/oms-integration-signed.psbt --network signet --integration-test-seed
```

In the Sparrow signet watch wallet, first open the original PSBT and freeze the transaction to be signed, then import the signature-only file with Load Transaction. Sparrow should merge and automatically finalize it without broadcasting. Core runs decodepsbt, combinepsbt, analyzepsbt, finalizepsbt, and decoderawtransaction offline on an isolated temporary regtest node with networking disabled; this does not require signet chain data on the node. Addresses in Core JSON are displayed as bcrt for the node's network; this does not affect checks of the raw transaction, scripts, or signatures.

This signet file was not checked against a networked mempool or broadcast. To verify transaction execution independently, use the mining, finalization, and `testmempoolaccept` steps in `ci/regtest-e2e.sh`. Sparrow displays High Fee for this case; `oms-core` does not warn under the established 25% / 120 sat/vB thresholds. Security policy was not changed to match the UI.

## M6 two-input manual integration fixture

`m6-two-input-unsigned.psbt` is a public two-input PSBT constructed on 2026-10-24 with Bitcoin Core 31.1 in a separate temporary regtest data directory. The account source is the `64d6b690`, `m/84h/1h/0h` tpub already observed in Sparrow above. The Sparrow account snapshot is `sparrow-observer.json` in this directory (originally stage 3 acceptance preparation evidence, SHA-256 `38bc31f83d12da27d5b1f288d9dd5ac94917ce7006df2d9008c5e6afa849e2dd`). The generator is `generate-m6-multi.py`; full addresses, paths, amounts, inputs, source digests, and Core pre-analysis are recorded in `m6-two-input-core-results.json`. This PSBT has SHA-256 `d0ee6266c7c82157f6c30cf25294c168b8d84e55987246f7cb96d308847ab462`.

The inputs are 100000 sat at receive/0 and 200000 sat at receive/1; outputs are 100000 sat at receive/2 and 199582 sat at change/0, with a 418 sat fee at approximately 2 sat/vB. The unsigned PSBT's unsigned txid is `2341eae16c9604dd5c896ba6a369d055723df62a53e94527e56d4285fbdfd6e0`. Input outpoints come from one-off local regtest mining transactions, not Signet; the node had `networkactive=false` and zero connections. **Do not broadcast this transaction or describe these inputs as on-chain funds.** The temporary node and mining wallet were deleted when the script exited.

To regenerate, load the existing development environment, then run `python3 test-vectors/psbt/signet-integration/generate-m6-multi.py --out /tmp/oms-m6`. It requires installed `bitcoind` / `bitcoin-cli`, uses built-in Core functionality, and adds no project dependency. Newly generated outpoints and digests will differ; review the new output together with its Core JSON before replacing archived vectors.

[`m6-two-input-cli-signed.psbt`](m6-two-input-cli-signed.psbt) is a comparison file signed for the same public transaction by the CLI integration test backend (SHA-256 `417148d0d2de76ff6d4cb9897d2955e191f42eac22222520c84fe0745360c74d`). To review merging and finalization offline with Bitcoin Core, run the [verification script](judge-m6-result.py) below with `--signed` pointing to `test-vectors/psbt/signet-integration/m6-two-input-cli-signed.psbt` and `--out` saving results separately under `build/`. This file is only for software preflight; it does not prove card signing or a phone optical round trip.

For M6, open this PSBT in Sparrow using **File → Open Transaction**, check receive index 2, change index 0, and amounts, and play Sparrow's PSBT UR/BBQr to the phone. After the phone signs, scan its returned `crypto-psbt` with Sparrow and save the result separately. This fixture tests only account ownership, two-path signing, QR transport, and Core finalization; neither Sparrow nor Core may broadcast or query the network. After saving the Sparrow result, compare the transaction body and finalize using the network-disabled local Bitcoin Core 31.1 verification script:

```sh
python3 test-vectors/psbt/signet-integration/judge-m6-result.py \
  --unsigned test-vectors/psbt/signet-integration/m6-two-input-unsigned.psbt \
  --signed /path/to/card-multi-1.psbt \
  --out /path/to/card-multi-1-core.json
```

The script uses only Bitcoin Core, with no network, mempool check, or broadcast. It requires Core 31.1 and checks that the original and signed transaction bodies match, each input has a partial or final signature, `finalizepsbt` succeeds, and txid remains `2341eae16c9604dd5c896ba6a369d055723df62a53e94527e56d4285fbdfd6e0`. Actual phone scanning and Sparrow display remain pending M6; fixture generation does not substitute for them.
