# Pigeon Signer

Pigeon Signer（内部简称 OMS）运行在专用离线 Android 手机上，使用 Satochip 或 Keycard 硬件卡签署比特币交易。

1. 在 Sparrow 等观察钱包中构造交易，通过二维码将 PSBT 传给手机。
2. 手机独立核验输入和找零。用户核对收款地址、金额与费用后，按提示输入 PIN 并贴卡授权。
3. 硬件卡通过 NFC 返回签名。手机逐条验签，再通过二维码将已签 PSBT 传回观察钱包。

日常签名私钥留在卡内。手机在初始化或恢复写卡时短暂经手助记词，交易审核依赖可信的手机显示。功能与预期行为见[产品规格](docs/01-产品规格.md)，使用条件和风险见[安全边界](docs/02-威胁模型与安全边界.md)。

**当前仅供负责人及指定同事使用无真实资金的测试钱包进行内部测试。** 当前阶段、使用限制、未验证边界及真实资产使用前置条件见[当前状态与待办](docs/06-当前状态与待办.md)。

## 开发入口

首次开发先按[快速开始](docs/development/快速开始.md)配置环境，再通过[代码导航](docs/development/代码导航.md)定位实现。

| 任务 | 参考文档 |
| --- | --- |
| 领取任务、提交与交接 | [贡献指南](CONTRIBUTING.md) · [Agent 工作规则](AGENTS.md) |
| 理解模块边界与依赖 | [架构设计](docs/03-架构设计.md) |
| 修改交易核验与钱包规则 | [公共接口与交易规范](docs/04-接口与规范.md) |
| 修改二维码格式与扫描规则 | [二维码与数据交换](docs/protocols/二维码与数据交换.md) |
| 修改硬件卡接口与协议 | [卡片公共接口](docs/protocols/卡片公共接口.md) · [Satochip 协议](docs/protocols/Satochip.md) · [Keycard 协议](docs/protocols/Keycard.md) |
| 修改 Android 界面 | [UI 设计规范](docs/design/UI设计规范.md) · [页面流程](docs/design/页面流程.md) · [界面本地化](docs/development/Android界面本地化.md) |
| 判断审批权限、运行检查与验收 | [开发方法与验收原则](docs/05-开发方法与验收原则.md) · [测试与验收](docs/development/测试与验收.md) |
| 报告安全问题 | [安全报告渠道](SECURITY.md) |

## 仓库导航

- [crates/](crates/) 包含 Rust 交易核心、签名契约、硬件卡后端、开卡材料处理、FFI 与桌面工具。软件种子签名仅用于开发和测试。
- [app-android/](app-android/) 包含 Kotlin / Jetpack Compose 界面、生命周期管理、相机与 NFC 接入。
- [scripts/](scripts/) 构建原生库与绑定。[ci/](ci/) 执行检查，[test-vectors/](test-vectors/README.md) 保存测试来源与预期结果。
- [docs/](docs/) 收录现行规范与指南。[brandkit/](brandkit/README.md) 存放品牌素材和第三方标志清单。

## 许可证

代码采用 [MIT](LICENSE-MIT) / [Apache-2.0](LICENSE-APACHE) 双许可证。另见[第三方声明](THIRD_PARTY_NOTICES.md)和[参照代码复用原则](docs/03-架构设计.md#73-复用原则)。源码公开与 APK 分发由负责人决定。
