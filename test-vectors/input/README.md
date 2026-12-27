# Test cases for the built-in keyboard

> **Audience**: People implementing and verifying Android secret-input boundaries.

See `sources.json` for sources, pinned commits, file digests, and binary formats. Changes to sources or expectations require approval under [the source approval rules](../../docs/en/05-development-principles.md#21-source-approval-for-dependencies-and-test-vectors).

- The product asset `app-android/src/main/assets/bip39-english.txt` is the canonical original English wordlist, supplied under the MIT license. It contains all 2048 public words, not the word sequence of a test mnemonic.
- `utf8.bin` is produced by the external CPython built-in UTF-8 encoder. It covers the 1–4 byte scalar boundaries, NUL, and raw composed/decomposed accented input. It checks only the bytes sent, not seed derivation or NFKD normalization.
- The product input buffer accepts integer code points only and retains clearable bytes; Rust remains responsible for normalization.

To verify the binary expectations:

```bash
python3 test-vectors/input/generate.py
```

The script checks the approved digest before writing back the same public bytes. Changes to expectations require project approval first; expectations must not be inferred from OMS output.

`seed-ui.json` / `seed-ui.bin` record seven sets of public import vectors under A-024, including 12/24 words, empty/ASCII passphrases, Unicode composition/decomposition, and mixed scalars. `generate-seed-ui.py` independently generates fingerprints and mainnet BIP84 account 0 receive address 0 using the pinned python-mnemonic identity in the [existing wordlist source manifest](sources.json) and the bitcoinjs module in the 0.5.6 offline file identified by the [pinned Ian Coleman source manifest](../ian-coleman/sources.json). It cross-checks against the official BIP39 root key and BIP84 address. This is an external-library verification, not a browser UI exercise; it reproduces pinned public expectations without treating the current `ci/toolchain.json` policy value as a historical source identity.

The binary format consists of a BE u32 case count; for each case, a BE u32 word count and BE u16 word indices; a BE u32 code-point count and BE u32 code points; and the case name, fingerprint, and address, each as a BE u16 length followed by ASCII bytes. It is included only in the separate test APK.

```bash
python3 test-vectors/input/generate-seed-ui.py
```
