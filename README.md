# Pigeon Signer

An Open-Source Mobile Signer. Android 应用显示名为 **Pigeon Signer**，内部技术简称 **OMS**（Open-source Mobile Signer）。当前只维护一个 Android 产品，包名为 `org.oms.signer`；重设计前的界面和并存包仅保留在历史记录中。

运行在专用离线 Android 手机上的比特币 PSBT 签名器。电脑上的 Sparrow 观察钱包负责构造交易，手机通过二维码接收、独立审核并签名，再以二维码返回签名；手机与电脑日常只通过二维码交换数据。

| 模式 | 密钥与授权 |
| --- | --- |
| 种子模式 | 每次会话扫描 SeedQR / CompactSeedQR 或用内置词表键盘输入 BIP39 助记词，可选 passphrase；秘密在 Rust 内存中处理，会话结束擦除自有缓冲区并退出进程 |
| Satochip 卡片模式 | NFC 贴卡与 PIN 授权，日常派生与签名在卡内完成；支持卡片设置、种子生成或备份导入后的注入，以及独立恢复出厂 |

两种模式共用 Rust 核心的交易审核、地址核验与逐条验签，支持 PSBT v0、账户导出及地址核验，签名支持范围见下文。手机集成屏幕、相机与 NFC，无需组装专用硬件；手机系统的复杂性和内存副本也带来额外风险，卡片模式仍依赖手机可信显示。

**仅供负责人及指定同事在无真实资金的测试钱包上内部测试；独立安全审计完成前不宣称可以保护真实资产。** 详细能力、使用边界、验证范围与后续事项统一见[当前状态与待办](docs/06-当前状态与待办.md)。

## 从这里开始

首次开发按 **README → [快速开始](docs/development/快速开始.md) → [代码导航](docs/development/代码导航.md)** 阅读。执行任务前读 [AGENTS.md](AGENTS.md) 和[当前状态](docs/06-当前状态与待办.md)，按改动范围查规范。

| 你要做什么 | 入口 |
| --- | --- |
| 内部试用、备份与恢复 | [使用说明](docs/01-使用说明.md) |
| 配环境、首次构建 | [快速开始](docs/development/快速开始.md)，完整链路以 macOS 为已验证环境 |
| 找源码、理解调用链 | [代码导航](docs/development/代码导航.md) |
| 跑检查、构建或交付候选包 | [测试与验收](docs/development/测试与验收.md)；统一入口 `./ci/check-all.sh` |
| 处理秘密、交易验证或任何后端 | [威胁模型与安全边界](docs/02-威胁模型与安全边界.md) |
| 改模块、引入依赖、核对许可证 | [架构设计](docs/03-架构设计.md) |
| 实现接口、交易规则、二维码或卡协议 | [接口与规范](docs/04-接口与规范.md) |
| 判断审批权限、证据或验收结论 | [审批与验收原则](docs/05-开发方法与验收原则.md) |
| 领取任务、提交与交接 | [贡献指南](CONTRIBUTING.md)；安全报告见 [SECURITY.md](SECURITY.md) |
| 核对页面、查看原型 | [页面流程](docs/design/页面流程.md) |
| 追溯决定或验证依据 | [历史与证据](docs/reports/README.md)，入门无需阅读 |

工具配置完成后可先运行 `cargo test --workspace --locked`。它只覆盖 Rust 软件测试；完整机器护栏、设备与光学验收的准备和边界见开发指南。目前仓库没有 GitHub Actions 工作流，未声明分支保护已强制执行检查。

## 仓库导航

| 位置 | 内容 |
| --- | --- |
| [crates/](crates/) | Rust core、后端契约、种子/Satochip 后端、FFI 与桌面工具 |
| [app-android/](app-android/) | Kotlin / Jetpack Compose 页面、生命周期、相机、二维码与 NFC |
| [test-vectors/](test-vectors/README.md) | 公开测试合同、固定来源与预期结果 |
| [ci/](ci/) | 机器护栏、设备与专用卡裁判；用途见[测试指南](docs/development/测试与验收.md#8-工具分类) |
| [scripts/](scripts/) | Android 原生库与绑定构建 |
| [docs/reports/](docs/reports/README.md) | 审批、历史报告与证据入口；原始历史证据和旧工具另存 `archive` 分支 |

当前开发候选支持 P2PKH、P2SH-P2WPKH、P2WPKH 及 BIP86 P2TR 单签（Taproot 仅种子与 0.16），默认 P2WPKH。Seeker USB 定点检查已执行；物理扫码、真卡签名及掉卡续签仍待验收，证据范围见[当前状态](docs/06-当前状态与待办.md)。

当前开发候选在 Android 提供原生 P2WSH 多签。完整配置须核对全部共同签名者和门限；无描述符时须确认风险后才能继续签名。软件、Seeker 定点检查、负责人贴卡反馈及待测范围见[当前状态](docs/06-当前状态与待办.md)。

## 未来方向

任意 miniscript、iOS、Taproot 脚本路径、种子工具（SeedQR 导出、种子模式生成与备份校验、掷骰子／拍照熵、BIP85）、其他卡种（如 Keycard）及 Satochip 出厂证书验证。它们不因维护工作自动启动，Rust 核心保留跨平台复用目标，不承诺交付日期或启动顺序。

iOS 需要可用 iPhone 与付费 Apple 开发者账号，App Store 加密货币应用上架的组织身份等平台要求需启动时核实；出厂证书验证需正品卡样本或实测证据及证书解析依赖审批。真实资产使用前置条件与公开发布前要求分别见[后续事项](docs/06-当前状态与待办.md#4-后续事项)，不以是否发布代替资产使用要求。

## 许可证

代码采用 [MIT](LICENSE-MIT) / [Apache-2.0](LICENSE-APACHE) 双许可证，源码公开与 APK 分发由负责人决定。第三方测试数据见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)，参照代码使用边界见[架构设计](docs/03-架构设计.md#73-复用原则)。
