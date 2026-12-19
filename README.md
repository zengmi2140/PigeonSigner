# Pigeon Signer

**English** · [简体中文](README.zh-CN.md)

Review Bitcoin transactions on a dedicated offline Android phone and sign them with a Satochip or Keycard over NFC. Your watch-only wallet prepares and broadcasts the transaction. QR codes carry the transaction between the wallet and the phone.

> [!WARNING]
> **Internal testing only. Do not use real funds.** Testing is restricted to the project owner and designated testers using unfunded wallets. The project has not completed an independent security audit or full end-to-end testing with a phone camera and physical cards. There is no public APK.

## How signing works

1. **Prepare.** In a watch-only wallet such as Sparrow, create a partially signed Bitcoin transaction (PSBT) and display it as a QR code.
2. **Review.** Scan the code with the offline phone. Pigeon Signer checks the inputs and identifies change against the wallet you registered. Any output it cannot verify as change is shown as a payment. Check the recipients, amounts and fee before entering your PIN and tapping the card.
3. **Return.** The card signs over NFC. The phone verifies each signature and displays the signed PSBT as a QR code. Scan it back into your wallet to finish the transaction.

During routine signing, private keys stay on the card. The phone briefly handles recovery words when you set up or restore a wallet on a card. You must trust the phone to display the transaction accurately. The card cannot check the recipient or amount for you.

## Current scope

The Android implementation covers Bitcoin mainnet and Signet, with separate wallets for each network. It targets Satochip 0.12 and 0.16 and Keycard 4.0. Physical testing covers only specific device and applet combinations. See [test coverage and limitations](docs/06-当前状态与待办.md) before interpreting compatibility claims.

Read the [security model](docs/02-威胁模型与安全边界.md) for trust assumptions and recovery risks. To report a suspected vulnerability, follow the [security policy](SECURITY.md). Keep details out of public issues and pull requests.

## Development

The linked guides are currently in Chinese. Start with the [macOS build guide](docs/development/快速开始.md). You can build the Android app without a phone, card or reader.

With the pinned [Rust toolchain](rust-toolchain.toml), you can run the transaction core tests separately.

```sh
cargo test --locked -p oms-core
```

For changes, follow the [contribution guide](CONTRIBUTING.md) and [testing requirements](docs/development/测试与验收.md). The [code map](docs/development/代码导航.md) traces calls across Kotlin and Rust.

| Area | Source and documentation |
| --- | --- |
| Transaction review and signing | [Rust crates](crates/) · [Architecture](docs/03-架构设计.md) · [Transaction rules](docs/04-接口与规范.md) |
| Offline phone | [Android app](app-android/) · [Product specification](docs/01-产品规格.md) · [QR formats](docs/protocols/二维码与数据交换.md) |
| NFC cards | [Card interface](docs/protocols/卡片公共接口.md) · [Satochip](docs/protocols/Satochip.md) · [Keycard](docs/protocols/Keycard.md) |
| Verification | [Public test vectors](test-vectors/README.md) · [Checks](ci/) · [Build scripts](scripts/) · [Independent verification](docs/05-开发方法与验收原则.md) |

## License

Project code is available under your choice of [MIT](LICENSE-MIT) or [Apache-2.0](LICENSE-APACHE). See [third-party notices](THIRD_PARTY_NOTICES.md) for other code, data and artwork.
