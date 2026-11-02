# Pigeon Signer

An Open-Source Mobile Signer.

Android 应用显示名为 **Pigeon**；内部技术简称 **OMS**，取自 Open-source Mobile Signer。

运行在专用离线 Android 手机上的比特币 PSBT 签名器。手机通过二维码与 Sparrow 观察钱包交换交易，在本地审核后使用种子或 Satochip 智能卡签名。

当前内部候选版包含两种模式，支持 PSBT v0、BIP84/P2WPKH 单签输入、账户导出及地址核验。核心逻辑用 Rust 实现，Android 使用 Kotlin 与 Jetpack Compose；iOS、多签和 Taproot 输入签名属于[后续路线图](docs/01-项目定位与路线图.md#8-路线图)。

**当前仅供负责人及指定同事内部测试，限无真实资金的测试钱包；独立安全审计完成前不宣称可以保护真实资产。** 当前状态、使用边界与待办见[当前状态与待办](docs/06-开发计划.md)；真实资产使用的前置条件见其第 3.3 节。

## 开始使用与开发

- 内部测试操作：[使用说明](docs/00-使用说明.md)。手机需开启飞行模式并关闭 Wi-Fi、蓝牙；卡片模式需实测兼容的 NFC 手机与已初始化的卡。
- 首次参与开发：[快速开始](docs/development/快速开始.md)。当前完整构建链路以 macOS 为已验证环境。
- 修改某个功能：[代码导航](docs/development/代码导航.md)与 [AGENTS.md](AGENTS.md)。
- 验证改动：[测试与验收](docs/development/测试与验收.md)。本地统一入口是 `./ci/check-all.sh`，设备与光学验收另行执行。
- 提交贡献：[CONTRIBUTING.md](CONTRIBUTING.md)。安全问题按 [SECURITY.md](SECURITY.md) 联系负责人。
- 按任务查资料：[文档地图](docs/README.md)。

工具配置完成后，在仓库根目录运行桌面检查：

```bash
cargo test --workspace --locked
```

这只运行软件测试。完整机器护栏还依赖固定 Android 工具链与离线 Bitcoin Core，安装和缓存准备步骤见快速开始。

## 仓库导航

| 位置 | 内容 |
| --- | --- |
| [crates/](crates) | Rust core、后端契约、种子/Satochip 后端、FFI 与桌面验证工具 |
| [app-android/](app-android) | Android 页面、生命周期、相机、二维码与 NFC 适配 |
| [test-vectors/](test-vectors/README.md) | 公开测试合同、固定来源与预期结果 |
| [ci/、scripts/](docs/development/工具索引.md) | 本地检查、构建及特定版本验收工具 |
| [docs/reports/](docs/reports/README.md) | 审批记录、阶段报告归档与证据索引 |
| `archive` 分支 | 阶段 0–6 的原始证据、早期实验与历史验收工具，见[证据索引](docs/reports/archive/证据索引.md) |

目前仓库提供本地检查脚本，没有配置 GitHub Actions 工作流或声明远端分支保护已强制执行这些检查。

## 许可证

项目代码采用 [MIT](LICENSE-MIT) / [Apache-2.0](LICENSE-APACHE) 双许可证。第三方测试数据见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)，依赖与参照代码的使用边界见[架构设计第 7 节](docs/03-架构设计.md#7-代码复用计划)。源码公开和 APK 分发由负责人另行决定。
