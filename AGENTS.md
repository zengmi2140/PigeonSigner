# AGENTS.md：Pigeon Signer

## 工程原则

1. **正确性优先**：不为表面整洁牺牲安全性与可靠性。
2. **边界明确**：守住模块职责与下方架构不变量。
3. **小步可审查**：独立目标拆分改动，避免无关修改。
4. **测试作证据**：用匹配范围的检查与外部裁判支撑结论，如实记录未测项。
5. **保护工作区**。修改前查看 `git status`，保留已有改动。沿用项目约定，避免无关重构和不必要的新依赖。

## 按任务阅读

| 任务 | 参考文档 |
| --- | --- |
| 首次接手 | [README](README.md) → [快速开始](docs/zh-CN/development/quick-start.md) → [代码导航](docs/zh-CN/development/code-navigation.md) |
| 布局 / 跳转 / 文案 | [UI 规范](docs/zh-CN/design/ui-guidelines.md)、[页面流程](docs/zh-CN/design/page-flow.md)、[本地化](docs/zh-CN/development/android-localization.md) |
| 交易审核展示 | [01](docs/zh-CN/01-product-specification.md)、[02](docs/zh-CN/02-threat-model.md)、[04](docs/zh-CN/04-interfaces.md#32-交易确认界面)、[UI 规范](docs/zh-CN/design/ui-guidelines.md) |
| 交易验证 | [02](docs/zh-CN/02-threat-model.md)、[04](docs/zh-CN/04-interfaces.md#31-psbt-验证规则)、[05](docs/zh-CN/05-development-principles.md) |
| 硬件卡后端 / 协议 | [02](docs/zh-CN/02-threat-model.md)、[卡片公共接口](docs/zh-CN/protocols/card-interface.md)、[Satochip](docs/zh-CN/protocols/satochip.md) / [Keycard](docs/zh-CN/protocols/keycard.md) |
| 二维码 | [02](docs/zh-CN/02-threat-model.md)、[二维码与数据交换](docs/zh-CN/protocols/qr-codes.md)、[04](docs/zh-CN/04-interfaces.md)、[UI 规范](docs/zh-CN/design/ui-guidelines.md) |
| 依赖 / 模块边界 | [03](docs/zh-CN/03-architecture.md)、[05](docs/zh-CN/05-development-principles.md) |
| 产品功能与支持范围 | [01](docs/zh-CN/01-product-specification.md)、[页面流程](docs/zh-CN/design/page-flow.md)，公开介绍同步[英文](README.md)与[中文](README.zh-CN.md) |
| 安全披露、权限与数据处理 | [02](docs/zh-CN/02-threat-model.md)、[SECURITY](SECURITY.zh-CN.md)、[条款](TERMS.md)、[隐私政策](PRIVACY.md)及[应用内文本](docs/zh-CN/development/android-localization.md#使用条款与隐私政策) |
| 构建与工具链 | [快速开始](docs/zh-CN/development/quick-start.md)、[固定环境与可重复构建](docs/zh-CN/development/reproducible-builds.md) |
| 测试与验收 | [检查分级与专项验收入口](docs/zh-CN/development/testing.md) |
| 兼容性与实测结论 | [验收证据](docs/zh-CN/development/testing/evidence.md) |
| 候选 APK / 发布 | [测试与验收](docs/zh-CN/development/testing.md#1-提交前的统一入口)、[发布验收](docs/zh-CN/development/testing/release-testing.md) |
| 上游贡献 / 安全报告 | [CONTRIBUTING](CONTRIBUTING.zh-CN.md) · [SECURITY](SECURITY.zh-CN.md) |

接触秘密、交易验证或后端前必读 [02](docs/zh-CN/02-threat-model.md)。

## 架构不变量（违反任何一条即为缺陷）

1. **交易策略只在 `oms-core`**：PSBT/找零/地址核验、签名计划与验签不得在别处实现。
2. **`oms-core` 不感知秘密与硬件**：只经 `oms-signer-api` 认识后端。
3. **后端只能拒绝，不能放行**。
4. **每条签名由 core 用预期公钥独立验签**后才计进度并写回。
5. **钱包独立于 PSBT**：账户只读自硬件卡；导入多签须匹配本机账户并经确认；PSBT 不得建档或改策略，未证找零按付款展示。
6. **签名计划先于后端并绑定会话**：授权与续签实时核对 `get_account`（续签另核预期公钥），取消后丢弃迟到回调。
7. **秘密会话与临时钱包不跨重启**：取消、退出、多窗口或离线门禁失守即终结秘密进程；失焦分级与档案重锁见 [02](docs/zh-CN/02-threat-model.md)。
8. **产品 Rust 隔离平台**：不联网、不打印、不碰文件系统（`oms-cli` 除外）；`oms-pcsc` 不进手机发布图。
9. **日常私钥留卡内**：无软件种子签名；仅开卡/恢复写卡短暂经手助记词；相机不收种子二维码。
10. **依赖自上而下且后端隔离**：细则见 [03](docs/zh-CN/03-architecture.md)；`oms-signer-seed-testing` 不进 `oms-ffi` 发布图。
11. **新增后端不改 `oms-core`、`oms-signer-api` 与已有后端**；若现有接口无法满足需求，先说明原因、影响范围和安全影响，取得当前项目维护者明确批准后再修改公共契约或已有实现。
12. **`Signer` 对 UI 异步、Rust 侧阻塞并逐条回调**，可中断、取消、续签（[04](docs/zh-CN/04-interfaces.md#1-signer-契约)）。

## 秘密与禁止事项

- **秘密**（助记词/词序号、种子、passphrase、派生私钥、PIN、PUK、会话密钥）：Rust 侧集中于 `secret` 模块，用 `Zeroizing`，无 `Clone`，`Debug` 输出 `"<redacted>"` 并有擦除测试；Kotlin/Swift 不用 `String`、传入后 `fill(0)`、不进存储/备份/剪贴板/日志/可恢复状态、仅用内置键盘；秘密输出禁令、分层擦除与 `FLAG_SECURE` 细则见 [02](docs/zh-CN/02-threat-model.md)。
- **Android 与依赖**：只构建安装 [Pigeon Signer](ci/android-package-id.txt)（禁用 `org.oms.signer.redesign`）；无 `INTERNET`、`allowBackup=false`、禁接 Play/ML Kit/上报 SDK；公开档案硬件密钥保护见 [02](docs/zh-CN/02-threat-model.md)。只用 [03](docs/zh-CN/03-architecture.md#61-rust-直接依赖白名单) 白名单 crate，不手写密码学、不批量 `cargo update`，提交 `Cargo.lock`；依赖变更按 [05](docs/zh-CN/05-development-principles.md#21-依赖与测试向量的来源审批) 审批。
- **禁令**：Rust 库禁 `println!`/`eprintln!`/`dbg!`/`log::*`、手写 `unsafe`（`oms-ffi` 仅允许 UniFFI 生成）及 `std::net`/`fs`/`process`/`env`；测试助记词、故障注入和夹具不进产品代码，禁止为自动化在产品中增加种子或 PSBT 注入后门。
- **设备与真卡**。禁止使用真实资产测试。操作前由设备或测试卡所有者或其授权管理人明确许可目标与操作范围。初始化、擦写、重置、修改管理密钥或可能耗尽重试次数的操作须单独授权。未知 PIN 不猜测、不重试。
- **人工决策**。按 [05](docs/zh-CN/05-development-principles.md#2-验证依据与可复核性)区分本地与上游权限。安全决策不明确时先请当前项目维护者确认。AI 可以核验来源、执行检查和复查代码，不得自行批准、绕过或放宽护栏，也不得把复查记为独立人工审查。
- **外部操作**。Agent 推送、合并、修改远端设置、广播交易或发布前，须由相应仓库、交易或发布渠道的权限持有人明确授权。

## 开发与验证

- 按[验收范围规则](docs/zh-CN/development/testing.md#验收范围规则)选择受影响流程。检查分级及 `./ci/check-all.sh` 触发条件以[统一入口](docs/zh-CN/development/testing.md#1-提交前的统一入口)为准。
- 记录实际执行的检查、结果和未测范围。缺少设备时继续可独立完成的验证。不得用模拟器或向量结果推断真卡或光学验收通过。
- 先读固定向量，用失败用例复现问题，再补齐正反向测试。真卡用例标 `#[ignore]`，获授权后显式运行。不得对外部输入直接调用 `unwrap()`。
- 保留金额、找零、签名、授权、秘密生命周期、资源上限及超限拒绝的自动化覆盖。公开向量与真实秘密隔离，在 `test-vectors/` 保留固定输入、预期结果、来源版本、摘要及配套脚本。人工验收缺失只阻塞相关结论。
- 决策先改文档再改代码。按上方「按任务阅读」同步对应规范。来源审批标准和验证依据归 [05](docs/zh-CN/05-development-principles.md)。工程文档原文用中文（头部只写读者，不写日期/版本），代码和注释用英文。

## 上游贡献

向 Pigeon Signer 提交改动时，按[贡献指南](CONTRIBUTING.zh-CN.md)关联问题、提交验证证据并接受上游审查。支撑现行结论的摘要归[验收证据](docs/zh-CN/development/testing/evidence.md)。疑似漏洞按[安全报告指南](SECURITY.zh-CN.md)私下报告。

## 仓库语言与翻译

- 面向贡献者的内容默认用英文。代码、注释、脚本说明和提示、提交信息、Issue 与 PR 模板、测试向量及其他辅助 README、第三方声明和许可证构建说明只维护英文。欢迎用中文或英文交流。
- 每次发布的 Release Notes 必须同时提供英文和简体中文，英文在前。两版的变更、风险提示和已知限制须一致，发布前按[发布验收清单](docs/zh-CN/development/testing/release-testing.md#4-公开分发检查清单)核对。
- 根目录 README、CONTRIBUTING、SECURITY 保留双语，英文文件为默认入口，中文原文用 `.zh-CN.md`，顶部互链。README 两版同步核对公开事实与风险声明，CONTRIBUTING 和 SECURITY 复用工程文档的摘要检查。
- AGENTS.md 保持中文。产品、架构、安全等需要反复研读和决策的工程规范保留双语。条款和隐私政策文件保留英文，应用内本地化沿用现行规则。不得为统一语言修改固定测试数据、第三方原文、协议字段或历史证据。
- 以 `docs/zh-CN/` 为准，`docs/en/` 使用相同的相对路径和小写英文文件名，单词用连字符分隔。新增、移动或删除文档时同步更新两边和 `docs/README.md`。工程文档通过索引选择语言，正文不逐篇添加切换链接。
- 按改动段落同步，先理解读者要做什么，再用自然的技术英语表达。保留命令、标识符、数值、否定、例外、安全要求和实测范围，链接指向同语言目标及正确锚点。外部贡献者可只改一种语言，由维护者协调同步，英文不得单独改变工程决策。
- 对纳入摘要检查的文件，核对译文后，用中文文件原始字节的 SHA-256 更新英文首行 `<!-- source-sha256: 64位小写十六进制摘要 -->`。禁止只刷摘要。运行 `python3 ci/check-docs.py` 并报告缺译和过期项。摘要不证明语义正确，AI 复核不等于人工审查。
