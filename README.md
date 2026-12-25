<p align="center"><img src="docs/assets/pigeon-signer.svg" width="96" alt="Pigeon Signer"></p>

# Pigeon Signer

**English** · [简体中文](README.zh-CN.md)

**Turn a dedicated offline Android phone and an NFC smart card into a Bitcoin signing device.**

Review transactions on the phone’s screen, tap your card to sign, and exchange transactions with your watch-only wallet using QR codes.

> [!WARNING]
> **Internal testing only. Do not use real funds.** Testing is limited to the project owner and designated testers using unfunded wallets. Core camera-to-card signing flows have passed internal testing on a single Android 16 (API 36) physical device with Sparrow, but results only cover tested combinations. The project has not had an independent security audit, and most of its code was written by AI. No public APK is available.

## Why Pigeon Signer?

Many Android phones already have a large screen, a camera, and an NFC reader. A smart card can store private keys and sign transactions. Pigeon Signer explores whether pairing the two can make a dedicated Bitcoin signing device accessible to people who already own a suitable phone.

The screen gives you room to check where your bitcoin will go. For example, if a wallet sends back change, Pigeon Signer checks the address against your registered wallet. **Any output it cannot verify as change appears as a payment.**

A common signing interface lets developers add support for different cards while keeping the same transaction checks. The Rust components, protocol documentation, and test vectors are also available to developers building other Bitcoin tools.

## How it works

```mermaid
sequenceDiagram
    participant W as Watch-only wallet
    participant P as Offline phone
    participant C as NFC card
    W->>P: QR · PSBT for review
    P->>C: NFC · Request signatures after review
    C->>P: NFC · Signatures
    P->>W: QR · PSBT with verified signatures
```

1. **Prepare.** Create a partially signed Bitcoin transaction (PSBT) in a watch-only wallet such as Sparrow. Display it as a QR code.
2. **Review and sign.** Scan the code with the offline phone. Check each recipient, the amounts, change, and fee. Read any warnings before entering your PIN and tapping the card.
3. **Return.** The phone verifies each signature before adding it to the PSBT. Scan the result back into your wallet to collect any remaining signatures, finalize the transaction, and broadcast it when ready.

## Features

- **Offline operation.** The Android app has no Internet permission. It checks that airplane mode is on and Wi-Fi and Bluetooth are off.
- **Wallets.** Use a saved or temporary wallet. Single-signature options include Legacy, Nested SegWit, Native SegWit, and Taproot, depending on the card. Register a Native SegWit multisig wallet to review and partially sign transactions.
- **Address verification.** Check a receiving address against a saved wallet without tapping your card.
- **QR exchange.** Scan PSBTs in formats including UR and BBQr. Return signatures using UR `crypto-psbt`. See [QR formats](docs/protocols/二维码与数据交换.md) for import and export details.
- **Networks and languages.** Bitcoin mainnet and Signet wallets are kept separate. The interface supports English and Simplified Chinese.

## Security model

**You must trust the phone to show the correct recipient and amount.** The card cannot check those details for you. A compromised phone can mislead you even when it is offline.

Private keys stay on the card during routine signing. When you set up or restore a wallet on a card, the phone briefly handles recovery words. The phone and its operating system must protect that sensitive input.

Pigeon Signer checks incoming transactions against a wallet registered independently of the PSBT. A transaction cannot define or change the wallet policy. Read the [security model](docs/02-威胁模型与安全边界.md) for the trust assumptions and recovery risks.

## Supported hardware

The signing workflow requires a dedicated Android phone with NFC and a camera. Physical phone tests so far cover selected configurations on a single Android 16 (API 36) physical device.

| Card and target version | Evidence to date |
| --- | --- |
| Satochip 0.12 | Simulator tests, desktop PC/SC BIP84 cross-checks, and Android 16 physical tests covering 24-word setup/write, P2WPKH single-sig, and multi-input tap-resume |
| Satochip 0.16 | Simulator tests, desktop PC/SC BIP84/BIP86 cross-checks, and Android 16 physical P2TR multi-input tap-resume (blank-card PIN setup and factory reset untested) |
| Keycard 4.0 | Desktop PC/SC and Android 16 physical tests covering setup, P2TR tap-resume, native P2WSH 2-of-2 optical multisig, multisig error checks, large BBQr/UR round-trips, and offline Bitcoin Core 31.1 verification (self-signed card; official production cards untested) |

Check [test coverage and limitations](docs/06-当前状态与待办.md) for the specific operations tested. Results for one applet or device do not establish compatibility with other versions.

## Under the hood

The [Android app](app-android/) uses UniFFI to call Rust. The transaction core decides what can be signed. A card backend can refuse a request but cannot override that decision.

| Component | What to explore |
| --- | --- |
| [Transaction core](crates/oms-core/) | PSBT validation, change detection, signing plans, and signature verification |
| [Signer API](crates/oms-signer-api/) | The shared contract for hardware backends |
| [Satochip](crates/oms-signer-satochip/) and [Keycard](crates/oms-signer-keycard/) | NFC card implementations and [protocol documentation](docs/protocols/) |
| [Public test vectors](test-vectors/README.md) | Cases you can reuse to compare implementations, with [independent verification methods](docs/05-开发方法与验收原则.md) |

See the [architecture](docs/03-架构设计.md) and [code map](docs/development/代码导航.md) to trace a signing request across Kotlin and Rust.

## Getting started

The linked guides are currently in Chinese. Follow the [macOS build guide](docs/development/快速开始.md) to build the Android app. You can build it without a phone, card, or reader.

With the pinned [Rust toolchain](rust-toolchain.toml), run the transaction core tests from the repository root.

```sh
cargo test --locked -p oms-core
```

See the [testing guide](docs/development/测试与验收.md) for additional checks.

## Roadmap

- Expand QR exchange testing to BlueWallet and Nunchuk.
- Test additional Android devices, older Android versions, and official production cards.
- Complete formal release signing, enable public vulnerability reporting, and invite external security review after the source is public.

Follow [project status](docs/06-当前状态与待办.md) for results and outstanding work.

## Contributing

You can contribute without hardware. Start with a transaction test vector, review a wallet policy check, or document a QR compatibility issue. We also welcome work on card protocols, Android accessibility, and translations. Read the [contribution guide](CONTRIBUTING.md) before submitting changes.

## Terms and privacy

Pigeon Signer is a non-custodial, offline Bitcoin signer. The Android app requires no account and does not request internet access.

Before using it, review the [Terms of Use](TERMS.md), [Privacy Policy](PRIVACY.md), and [security model](docs/02-威胁模型与安全边界.md).

## Security

Report suspected vulnerabilities through the [security policy](SECURITY.md). Keep sensitive details out of public issues and pull requests.

## License

Choose [MIT](LICENSE-MIT) or [Apache-2.0](LICENSE-APACHE) for the project code. See [third-party notices](THIRD_PARTY_NOTICES.md) for other code, data, and artwork.
