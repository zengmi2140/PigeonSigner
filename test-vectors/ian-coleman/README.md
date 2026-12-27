# Checking oms-cli account against Ian Coleman’s offline tool

> **Audience**: Developers verifying the output of `oms-cli account`.

Operated by AI (Droid); see [section 2.2 of 05](../../docs/en/05-development-principles.md#22-reviewing-external-tool-results) for review requirements.

- Tool: the pinned historical source is the Ian Coleman BIP39 `0.5.6` offline bundle in the [Ian Coleman source manifest](sources.json). The script verifies its path and digest against the manifest before running. The manifest records historical source identity and does not replace current tool policy.
- Method: `compare.py` drives system Chrome headlessly through Playwright, with an offline browser context that blocks and records all non-`file://` requests. The current comparison also explicitly checks the Ian Coleman policy value in `ci/toolchain.json`; this run made zero external requests.
- Input: public BIP84 test mnemonic (from `../bip/bip84.json`), no passphrase, network “BTC - Bitcoin Testnet”, BIP84 page coin 1 and account 0. Signet and testnet share extended public key versions and the bech32 prefix `tb`; the tool has no separate signet option.
- Command compared: `cargo run -p oms-cli -- account --network signet --path m/84h/1h/0h --test-seed`.

| File | Contents |
| --- | --- |
| `ian-coleman-signet-84h-1h-0h.json` | Pinned raw tool output: account vpub, paths / addresses / public keys for the first three receive and first change addresses, and the tpub at path `m` on the BIP32 page |
| `compare.py` | Collection and comparison script |

All comparison checks passed: no external requests; master fingerprint; origin and tpub in the descriptor; and each of the four addresses' path, address, and public key. The script uses the Python standard library for two auxiliary checks: converting the vpub prefix to tpub and calculating the fingerprint as hash160 of the public key at `m`. All inputs to these checks come from the tool output.

## Rerunning

M7's `m7-account.json` uses the public word indices from A-014. `generate-m7.py` runs the pinned Coleman bundle specified by the [source manifest](sources.json) in a Node VM without network APIs, references the [existing input source manifest](../input/sources.json) for wordlist identity, and outputs the signet account and `/0/0` public key. It is checked against the existing Sparrow watch-only wallet snapshot and public derivation information from a Sparrow-exported PSBT. This reuses historical evidence; it does not reimport the mnemonic into Sparrow for this run or rewrite historical sources as current `toolchain.json` policy values. Reproduce with `python3 test-vectors/ian-coleman/generate-m7.py [output file]`.

`m7-browser-account.json` is raw public output from actual interaction with the Coleman 0.5.6 browser UI using the same input. `generate-m7-browser.py` uses installed Playwright Chromium with an offline browser context and blocks all non-`file://` requests. The script checks the tool and wordlist against the [source manifest](sources.json) and [existing input source manifest](../input/sources.json), converts vpub to tpub, calculates the fingerprint from the root public key, and compares with `m7-account.json` and existing Sparrow evidence. Two generations were byte-for-byte identical, with zero external requests. Reproduce with `python3 test-vectors/ian-coleman/generate-m7-browser.py [output file]`.

`card-entropy-oracle.cjs` is called by `../bip/generate-card-entropy-mix.py`. It runs jsbip39, sjcl, the English wordlist, and bitcoinjs from the pinned bundle in the source manifest in a Node VM without network APIs, converting 32 bytes of entropy to 24 words, a seed, and a Signet account. The pinned wordlist identity is in the [existing input source manifest](../input/sources.json).

The python-mnemonic commit recorded as a wordlist source and runtime Git checkout verification are distinct. The shared helper checks wordlist byte count and SHA; the two M7 generators only read the wordlist file and did not originally require a Git checkout, nor is one added now. Generators that execute the python-mnemonic Python module and check Git HEAD retain their existing checks. Reading a source field must not be described as a tested checkout.

Each script reads `OMS_DEV_TOOLS`; when unset, each retains its original `~/.local/share/oms-dev` fallback. The pinned-source helper does not read environment variables, create a shared default directory, or change consumers' tool-root selection.

```bash
python3 test-vectors/ian-coleman/compare.py
```

Each run of `compare.py` writes tool and `oms-cli` output to `build/ian-coleman/`, without overwriting the committed file listed above.
