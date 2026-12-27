# Public test vectors and sources

> **Audience**: Developers, regression testers, and anyone independently verifying test results.

This directory contains public test vectors, pinned sources, and historical results from independent tools. Expected values come from specifications or external tools. Changes require approval under the [rules for test vector sources](../docs/en/05-development-principles.md#21-source-approval-for-dependencies-and-test-vectors). Never use any test keys, word indices, or QR codes with real assets.

| Directory | Role | Entry point |
| --- | --- | --- |
| bip/ | Official BIP32, BIP39, and BIP84 derivation vectors and extraction tools | [Details](bip/README.md) |
| psbt/ | Parsing, rejection, amount, and signature tests with source records | [Details](psbt/README.md) |
| psbt/signet-integration/ | Public integration fixtures and verification tools. See section 3 of the interface specification for the distinction between seed and card wallets. | [Details](psbt/signet-integration/README.md) |
| qr/ | Tests for QR codes, account export, and address lookup, including external SeedSigner PSBT and account samples | [Details](qr/README.md) |
| android-registry/ | Compatibility fixtures for Android registry data | [Details](android-registry/README.md) |
| input/ | Expected results for the built-in keyboard, UTF-8, and seed input | [Details](input/README.md) |
| satochip/ | Pinned protocol sources, synthetic cryptographic responses, and Android behavior contracts; the 0.16 archive is in satochip/v0.16/ | [Details](satochip/README.md) |
| keycard/ | Keycard Applet 4.0 / 4.0.1, official SDK/CLI versions, production/test CA anchors, SELECT parsing/classification, and v2 channel vectors | [Details](keycard/README.md) |
| ian-coleman/ | Independent desktop derivation comparison and collection scripts | [Details](ian-coleman/README.md) |

QR samples are in [qr/](qr/); Sparrow and Bitcoin Core signature behavior comparisons are in [psbt/signature-behavior/](psbt/signature-behavior/).

Follow the instructions in each directory to run generators and verification scripts. Regeneration can overwrite vectors and requires prior approval and digest verification. Inclusion here does not imply that a camera scan, a physical card test, or an independent check has passed.
