# Pigeon Signer

[English](README.md) · **简体中文**

用专用离线 Android 手机核对比特币交易，贴上 Satochip 或 Keycard 硬件卡，通过 NFC 完成签名。观察钱包负责构造和广播交易，手机与观察钱包通过二维码交换交易数据。

> [!WARNING]
> **仅供内部测试，禁止用于真实资产。** 目前仅限负责人及指定同事使用无真实资金的测试钱包。项目尚未完成独立安全审计，手机相机与实体卡的完整签名流程仍待验收。暂不公开分发 APK。

## 签名流程

1. **构造交易。** 在 Sparrow 等观察钱包中创建部分签名比特币交易（PSBT），将它显示为二维码。
2. **核对交易。** 用离线手机扫码。Pigeon Signer 根据已登记的钱包核验输入并识别找零，无法确认为找零的输出一律按付款展示。核对收款地址、金额和手续费后，输入 PIN 并贴卡授权。
3. **传回签名。** 硬件卡通过 NFC 返回签名。手机逐条验签，将已签 PSBT 显示为二维码。用观察钱包扫码，完成后续交易处理。

日常签名时私钥留在卡内。新建钱包或从备份恢复并写卡时，手机会短暂经手助记词。交易审核依赖手机如实显示交易内容，硬件卡无法替你核对收款方和金额。

## 当前范围

Android 版已实现比特币主网与 Signet 测试网的钱包隔离，适配目标为 Satochip 0.12、0.16 和 Keycard 4.0。真机实测仅覆盖部分设备与 Applet 组合，具体范围见[当前状态与待办](docs/06-当前状态与待办.md)。

信任假设和恢复风险见[安全模型](docs/02-威胁模型与安全边界.md)。发现疑似漏洞时，请按[安全报告指南](SECURITY.md)联系负责人，勿在公开 Issue 或 PR 中披露细节。

## 参与开发

首次构建请先阅读 [macOS 开发快速开始](docs/development/快速开始.md)。构建 Android 应用无需手机、硬件卡或读卡器。

准备好[指定的 Rust 工具链](rust-toolchain.toml)后，可以单独运行交易核心测试。

```sh
cargo test --locked -p oms-core
```

提交改动前请阅读[贡献指南](CONTRIBUTING.md)和[测试与验收](docs/development/测试与验收.md)。要追踪 Kotlin 与 Rust 之间的调用关系，可查阅[代码导航](docs/development/代码导航.md)。

| 领域 | 源码与文档 |
| --- | --- |
| 交易核验与签名 | [Rust 模块](crates/) · [架构设计](docs/03-架构设计.md) · [接口与交易规范](docs/04-接口与规范.md) |
| 离线手机 | [Android 应用](app-android/) · [产品规格](docs/01-产品规格.md) · [二维码格式](docs/protocols/二维码与数据交换.md) |
| NFC 硬件卡 | [卡片公共接口](docs/protocols/卡片公共接口.md) · [Satochip](docs/protocols/Satochip.md) · [Keycard](docs/protocols/Keycard.md) |
| 验证 | [公开测试向量](test-vectors/README.md) · [检查脚本](ci/) · [构建脚本](scripts/) · [独立验证方法](docs/05-开发方法与验收原则.md) |

## 许可证

项目自有代码可任选 [MIT](LICENSE-MIT) 或 [Apache-2.0](LICENSE-APACHE) 许可。其他代码、数据及图形的使用条款见[第三方声明](THIRD_PARTY_NOTICES.md)。
