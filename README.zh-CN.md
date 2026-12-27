<p align="center"><img src="docs/assets/pigeon-signer.svg" width="88" alt="Pigeon Signer"></p>

# Pigeon Signer

**为你的比特币智能卡，补上一块可信的屏幕。**

用一部专用离线 Android 手机，独立核对收款地址、金额、找零和手续费。确认无误后，通过 NFC 贴卡签名，再通过二维码将交易传回观察钱包。

[官网](https://pigeonsigner.com/) · [下载 APK](https://github.com/zengmi2140/PigeonSigner/releases/latest) · [核验 APK](#核验-apk) · [安全模型](#安全模型) · [文档索引](docs/README.md) · [English](README.md)

[![Release](https://img.shields.io/github/v/release/zengmi2140/PigeonSigner)](https://github.com/zengmi2140/PigeonSigner/releases/latest)
![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-16775a)
[![CI](https://img.shields.io/github/actions/workflow/status/zengmi2140/PigeonSigner/checks.yml?branch=main&label=CI)](https://github.com/zengmi2140/PigeonSigner/actions/workflows/checks.yml)
[![MIT or Apache-2.0](https://img.shields.io/badge/license-MIT%20or%20Apache--2.0-blue)](#许可证)

> [!WARNING]
> **公开测试版。** Pigeon Signer 尚未经独立安全审计。代码主要由 AI 编写。软件缺陷或操作失误可能导致资金损失。请先了解[安全模型](docs/zh-CN/02-threat-model.md)和[实测范围](docs/zh-CN/development/testing/evidence.md#兼容性与验证范围)，用测试钱包熟悉流程。如决定使用，建议仅使用小额资金。

![界面示意图，使用示例数据展示钱包选择、付款与找零核对、NFC 贴卡授权](docs/assets/signing-flow.zh-CN.webp)

*界面示意，使用[官网演示](https://pigeonsigner.com/)中的示例数据。*

## 为什么做 Pigeon Signer？

智能卡能保管私钥、签署交易，却没有屏幕让你看清自己签的是什么。如果手边有一部带摄像头和 NFC 的闲置手机，就可以让它专门离线使用，负责审核交易。准备和广播交易仍由观察钱包完成。

比如，观察钱包把一笔输出标为找零，Pigeon Signer 会根据你事先在手机上独立登记的钱包核验地址。**凡是无法确认为找零的输出，都会按付款展示。**

## 核心功能

- **独立审核交易。** 逐项核对收款方、金额、找零和手续费。无需贴卡，即可根据已保存的钱包核验收款地址。
- **开卡与恢复。** 新建钱包时默认同时使用手机和卡片提供的随机数。也可用 12 或 24 个助记词恢复钱包。
- **多卡与多钱包。** 统一管理 Satochip 和 Keycard 上的钱包，可长期保存或临时使用。比特币主网和 Signet 测试网的钱包相互隔离。
- **单签与多签。** 单签按卡片能力支持传统地址、嵌套隔离见证、原生隔离见证和 Taproot。登记原生隔离见证多签钱包后，可添加本方签名。
- **离线二维码交换。** 可导出公开账户，扫描 UR、BBQr 等格式的交易，签名后以 UR `crypto-psbt` 格式传回。详见[二维码与数据交换](docs/zh-CN/protocols/qr-codes.md)。

## 首次搭配 Sparrow 使用

请先确认[硬件要求](#硬件与观察钱包)，首次体验建议使用没有真实资金的单签测试钱包。

1. **安装应用。** 在另一台电脑上[下载](https://github.com/zengmi2140/PigeonSigner/releases/latest)并[核验 APK](#核验-apk)，再传到专用手机上安装。手机保持飞行模式，关闭 Wi-Fi 和蓝牙。
2. **添加钱包。** 贴上已有的测试卡读取账户，或初始化空白卡并核对备份。在手机上确认账户信息。
3. **建立观察钱包。** 在手机上用二维码导出公开账户，导入 Sparrow 作为观察钱包。在两台设备上比对网络、账户信息和收款地址。
4. **审核并签名。** 在 Sparrow 创建部分签名比特币交易（PSBT v0），将它显示为二维码。用离线手机扫码，逐项核对所有输出、手续费和风险提示，再输入 PIN 并贴卡签名。
5. **传回签名。** 用 Sparrow 扫回结果，由它完成交易组装和广播。练习时到组装完成即可，无需广播。

### 核验 APK

从[同一个发布页面](https://github.com/zengmi2140/PigeonSigner/releases/latest)下载 APK 和 `SHA256SUMS`，按页面中「安装包验证」的命令核对文件的 SHA-256 摘要、APK 签名和签名证书指纹。任何一项未通过，都请停止安装。

## 硬件与观察钱包

- **手机**　Android 8.0 及以上，配备 NFC 和摄像头
- **Satochip**　协议 0.12 或 0.16（未启用 2FA）
- **Keycard**　Applet 4.0 或 4.0.1
- **观察钱包**　Sparrow、BlueWallet、Nunchuk

## 安全模型

**你必须信任手机能够如实显示收款地址和金额。** 智能卡无法替你核对这些信息。即使断开网络，遭到入侵的手机仍可能显示误导性信息。Android 应用没有互联网访问权限，并会检查飞行模式已开启、Wi-Fi 和蓝牙已关闭。

日常签名时，私钥留在卡内。新建钱包或从备份恢复并写卡时，手机会短暂经手助记词。手机及其操作系统必须能够保护这些敏感输入。

收到的 PSBT 不能创建钱包或修改钱包策略。缺少完整多签配置时，应用无法确认交易是否属于预期钱包，也无法核验找零。使用前请阅读[安全模型与恢复风险](docs/zh-CN/02-threat-model.md)。

## 开发者指南

[Android 应用](app-android/) 通过 UniFFI 调用 Rust。[交易核心](crates/oms-core/) 负责 PSBT 核验、找零识别、签名计划与验签。卡片后端可以拒绝请求，但无权放行未通过核验的交易。

- **了解实现。** 从[架构设计](docs/zh-CN/03-architecture.md)和[代码导航](docs/zh-CN/development/code-navigation.md)入手，或对照 [Satochip](crates/oms-signer-satochip/) 与 [Keycard](crates/oms-signer-keycard/) 如何实现[统一签名接口](crates/oms-signer-api/)。
- **验证实现。** 参考[协议文档](docs/zh-CN/protocols/)、[公开测试向量](test-vectors/README.md)与[独立验证方法](docs/zh-CN/05-development-principles.md)。
- **从源码构建。** 在 macOS 或 Linux 上按[快速开始](docs/zh-CN/development/quick-start.md)构建。复现或核验构建产物请看[固定环境与可重复构建](docs/zh-CN/development/reproducible-builds.md)及[发布检查清单](docs/zh-CN/development/testing/release-testing.md#4-公开分发检查清单)。

安装项目指定的 [Rust 工具链](rust-toolchain.toml)后，可在仓库根目录运行交易核心测试，无需手机、智能卡或读卡器。

```sh
cargo test --locked -p oms-core
```

其他检查见[测试与验收](docs/zh-CN/development/testing.md)。

## 近期计划

- 在更多 Android 机型和旧版系统上测试。
- 邀请外部人员独立审查交易签名流程和硬件卡集成。

## 参与贡献

没有硬件也可以参与。你可以补充一个交易测试向量、审查一条钱包核验规则，或记录二维码兼容性问题。我们也欢迎卡片协议、无障碍体验和翻译方面的贡献。提交改动前请阅读[贡献指南](CONTRIBUTING.zh-CN.md)。

## 安全报告

发现疑似漏洞时，请按[安全报告指南](SECURITY.zh-CN.md)私下联系负责人，勿在公开 Issue 或 PR 中披露敏感细节。

## 使用条款与隐私

Pigeon Signer 是一款非托管签名工具，无需注册。使用前请阅读[使用条款（英文）](TERMS.md)和[隐私政策（英文）](PRIVACY.md)。应用内可在「设置 → 使用条款与隐私政策」查看中文全文。

## 许可证

项目代码可任选 [MIT](LICENSE-MIT) 或 [Apache-2.0](LICENSE-APACHE) 许可证。其他代码、数据和图形素材的许可信息见[第三方声明（英文）](THIRD_PARTY_NOTICES.md)。
