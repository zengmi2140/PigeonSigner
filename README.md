<p align="center"><img src="docs/assets/pigeon-signer.svg" width="88" alt="Pigeon Signer"></p>

# Pigeon Signer

**The missing screen for your Bitcoin smart card.**

Use a dedicated offline Android phone to check the recipient, amount, change and fee on a screen you trust. Tap your NFC card to sign, then return the transaction to your watch-only wallet by QR code.

[Website](https://pigeonsigner.com/) · [Download APK](https://github.com/zengmi2140/PigeonSigner/releases/latest) · [Verify APK](#verify-the-apk) · [Security model](#security-model) · [Documentation](docs/README.md) · [简体中文](README.zh-CN.md)

[![Release](https://img.shields.io/github/v/release/zengmi2140/PigeonSigner)](https://github.com/zengmi2140/PigeonSigner/releases/latest)
![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-16775a)
[![CI](https://img.shields.io/github/actions/workflow/status/zengmi2140/PigeonSigner/checks.yml?branch=main&label=CI)](https://github.com/zengmi2140/PigeonSigner/actions/workflows/checks.yml)
[![MIT or Apache-2.0](https://img.shields.io/badge/license-MIT%20or%20Apache--2.0-blue)](#license)

> [!WARNING]
> **Public beta.** Pigeon Signer has not undergone an independent security audit. Most of the code was written by AI. Bugs or mistakes can lead to loss of funds. Review the [security model](docs/en/02-threat-model.md) and [tested configurations](docs/en/development/testing/evidence.md#compatibility-and-validation-scope). Start with a test wallet. If you use real funds, use only small amounts.

![Interface preview with sample data showing wallet selection, payment and change review, and NFC card authorization](docs/assets/signing-flow.webp)

*Interface preview using sample data from the [website demo](https://pigeonsigner.com/).*

## Why Pigeon Signer?

A smart card can hold your keys and sign a transaction, but it has no screen to show you what you’re signing. A spare phone with a camera and NFC can provide that screen while staying offline. Your watch-only wallet prepares and broadcasts transactions.

Suppose your wallet labels an output as change. Pigeon Signer checks the address against the wallet you registered independently on the phone. **Any output it cannot verify as change appears as a payment.**

## Features

- **Independent review.** Check each recipient, amount, change output and fee. Verify a receiving address against a saved wallet without tapping your card.
- **Setup and recovery.** New wallets use randomness from both phone and card by default. You can restore a wallet from 12 or 24 recovery words.
- **Multiple cards and wallets.** Manage Satochip and Keycard wallets together. Save a wallet or use it temporarily. Bitcoin mainnet and Signet wallets stay separate.
- **Single-sig and multisig.** Choose Legacy, Nested SegWit, Native SegWit or Taproot, depending on the card. Register a Native SegWit multisig wallet to add your partial signature.
- **Offline QR exchange.** Export public account details, scan transactions in formats including UR and BBQr, and return signed data as UR `crypto-psbt`. See [QR formats](docs/en/protocols/qr-codes.md).

## Getting started with Sparrow

For a first run, use a single-signature test wallet with no real funds. Check the [hardware requirements](#supported-hardware-and-wallets) first.

1. **Install the app.** [Download](https://github.com/zengmi2140/PigeonSigner/releases/latest) and [verify the APK](#verify-the-apk) on a separate computer. Transfer it to the dedicated phone and install it. Keep airplane mode on and Wi-Fi and Bluetooth off.
2. **Add a wallet.** Tap an existing test card to read its account, or initialize a blank card and confirm your backup. Check the account details on the phone.
3. **Set up Sparrow.** Export the public account by QR code and import it into Sparrow as a watch-only wallet. Compare the network, account details and receiving address on both devices.
4. **Review and sign.** In Sparrow, display a partially signed Bitcoin transaction (PSBT v0) as a QR code. Scan it with the phone. Check all outputs, the fee and any warnings before entering your PIN and tapping the card.
5. **Return the signature.** Scan the result back into Sparrow. Sparrow can finalize and broadcast the transaction. For a practice run, stop before broadcasting.

### Verify the APK

Download the APK and `SHA256SUMS` from the [same release](https://github.com/zengmi2140/PigeonSigner/releases/latest). Follow the commands under **Verification** on that page. Check the file’s SHA-256, the APK signature and the signing certificate fingerprint before installing. Stop if any check fails.

## Supported hardware and wallets

- **Phone** — Android 8.0 or later with NFC and a camera
- **Satochip** — Protocol 0.12 or 0.16 with 2FA disabled
- **Keycard** — Applet 4.0 or 4.0.1
- **Watch-only wallets** — Sparrow, BlueWallet and Nunchuk

## Security model

**You must trust the phone to show the correct recipient and amount.** The card cannot check those details. A compromised phone can mislead you even offline. The Android app has no Internet permission. It checks that airplane mode is on and Wi-Fi and Bluetooth are off.

Private keys stay on the card during routine signing. During setup or recovery, the phone briefly handles recovery words. The phone and its operating system must protect them.

A PSBT cannot create a wallet or change its policy. Without a complete multisig configuration, Pigeon Signer cannot confirm that the transaction belongs to the intended wallet or verify change. Read the [trust assumptions and recovery risks](docs/en/02-threat-model.md) before use.

## For developers

The [Android app](app-android/) calls Rust through UniFFI. The [transaction core](crates/oms-core/) validates PSBTs, identifies change, plans signing and verifies signatures. A card backend can refuse a request but cannot override the core’s decision.

- **Explore the code.** Follow the [architecture](docs/en/03-architecture.md) and [code map](docs/en/development/code-navigation.md), or compare the [Satochip](crates/oms-signer-satochip/) and [Keycard](crates/oms-signer-keycard/) implementations of the [signer API](crates/oms-signer-api/).
- **Check an implementation.** Use the [protocol documentation](docs/en/protocols/), [public test vectors](test-vectors/README.md) and [independent verification methods](docs/en/05-development-principles.md).
- **Build from source.** Follow the [macOS and Linux quick start](docs/en/development/quick-start.md), [reproducible build guide](docs/en/development/reproducible-builds.md) or [release checklist](docs/en/development/testing/release-testing.md#4-public-distribution-checklist).

With the [pinned Rust toolchain](rust-toolchain.toml), run the core tests from the repository root without a phone, card or reader.

```sh
cargo test --locked -p oms-core
```

See the [testing guide](docs/en/development/testing.md) for additional checks.

## Roadmap

- Test more phones and older Android versions.
- Invite independent security reviews of transaction signing and card integrations.

## Contributing

You can contribute without hardware. Add a test vector, review a wallet policy check or document a QR compatibility issue. We also welcome contributions to card protocols, accessibility and translations. Read the [contribution guide](CONTRIBUTING.md) before submitting changes.

## Security reporting

Report suspected vulnerabilities privately through the [security policy](SECURITY.md). Keep sensitive details out of public issues and pull requests.

## Terms and privacy

Pigeon Signer is non-custodial and requires no account. Review the [Terms of Use](TERMS.md) and [Privacy Policy](PRIVACY.md) before using it.

## License

Choose [MIT](LICENSE-MIT) or [Apache-2.0](LICENSE-APACHE) for the project code. See [third-party notices](THIRD_PARTY_NOTICES.md) for other code, data and artwork.
