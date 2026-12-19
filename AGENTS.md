# AGENTS.md：Pigeon Signer

开工前读本文和 [06](docs/06-当前状态与待办.md) 当前阶段与相关待办（其余按需查阅）。只执行授权任务，不自行扩展范围；遇冲突、困难或不确定安全决策先报告。

## 工程原则

1. **正确性优先**：不为表面整洁牺牲安全性与可靠性。
2. **边界明确**：守住模块职责与下方架构不变量。
3. **小步可审查**：独立目标拆分改动，避免无关修改。
4. **测试作证据**：用匹配范围的检查与外部裁判支撑结论，如实记录未测项。

## 按任务阅读

| 任务 | 必读 |
| --- | --- |
| 首次接手 | [README](README.md) → [快速开始](docs/development/快速开始.md) → [代码导航](docs/development/代码导航.md) |
| 布局 / 跳转 / 文案 | [UI 规范](docs/design/UI设计规范.md)、[页面流程](docs/design/页面流程.md)、[本地化](docs/development/Android界面本地化.md) |
| 交易审核展示 | [01](docs/01-产品规格.md)、[02](docs/02-威胁模型与安全边界.md)、[04](docs/04-接口与规范.md#32-交易确认界面)、[UI 规范](docs/design/UI设计规范.md) |
| 交易验证 | [02](docs/02-威胁模型与安全边界.md)、[04](docs/04-接口与规范.md#31-psbt-验证规则)、[05](docs/05-开发方法与验收原则.md) |
| 硬件卡后端 / 协议 | [02](docs/02-威胁模型与安全边界.md)、[卡片公共接口](docs/protocols/卡片公共接口.md)、[Satochip](docs/protocols/Satochip.md) / [Keycard](docs/protocols/Keycard.md) |
| 二维码 | [02](docs/02-威胁模型与安全边界.md)、[二维码与数据交换](docs/protocols/二维码与数据交换.md) |
| 依赖 / 模块边界 | [03](docs/03-架构设计.md)、[05](docs/05-开发方法与验收原则.md) |
| 候选 APK / 发布 | [06](docs/06-当前状态与待办.md)、[测试与验收](docs/development/测试与验收.md#1-提交前的统一入口)、[发布验收](docs/development/testing/发布验收.md) |
| 协作 / 安全报告 | [CONTRIBUTING](CONTRIBUTING.md) · [SECURITY](SECURITY.md) |

接触秘密、交易验证或后端前必读 [02](docs/02-威胁模型与安全边界.md)。

## 架构不变量（违反任何一条即为缺陷）

1. **交易策略只在 `oms-core`**：PSBT/找零/地址核验、签名计划与验签不得在别处实现。
2. **`oms-core` 不感知秘密与硬件**：只经 `oms-signer-api` 认识后端。
3. **后端只能拒绝，不能放行**。
4. **每条签名由 core 用预期公钥独立验签**后才计进度并写回。
5. **钱包独立于 PSBT**：账户只读自硬件卡；导入多签须匹配本机账户并经确认；PSBT 不得建档或改策略，未证找零按付款展示。
6. **签名计划先于后端并绑定会话**：授权与续签实时核对 `get_account`（续签另核预期公钥），取消后丢弃迟到回调。
7. **秘密会话与临时钱包不跨重启**：取消、退出、多窗口或离线门禁失守即终结秘密进程；失焦分级与档案重锁见 [02](docs/02-威胁模型与安全边界.md)。
8. **产品 Rust 隔离平台**：不联网、不打印、不碰文件系统（`oms-cli` 除外）；`oms-pcsc` 不进手机发布图。
9. **日常私钥留卡内**：无软件种子签名；仅开卡/恢复写卡短暂经手助记词；相机不收种子二维码。
10. **依赖自上而下且后端隔离**：细则见 [03](docs/03-架构设计.md)；`oms-signer-seed-testing` 不进 `oms-ffi` 发布图。
11. **新增后端不改 `oms-core`、`oms-signer-api` 与已有后端**；若必须改，先停并报告。
12. **`Signer` 对 UI 异步、Rust 侧阻塞并逐条回调**，可中断、取消、续签（[04](docs/04-接口与规范.md#1-signer-契约)）。

## 秘密与禁止事项

- **秘密**（助记词/词序号、种子、passphrase、派生私钥、PIN、PUK、会话密钥）：Rust 侧集中于 `secret` 模块，用 `Zeroizing`，无 `Clone`，`Debug` 输出 `"<redacted>"` 并有擦除测试；Kotlin/Swift 不用 `String`、传入后 `fill(0)`、不进存储/备份/剪贴板/日志/可恢复状态、仅用内置键盘；秘密输出禁令、分层擦除与 `FLAG_SECURE` 细则见 [02](docs/02-威胁模型与安全边界.md)。
- **Android 与依赖**：只构建安装 [Pigeon Signer](ci/android-package-id.txt)（禁用 `org.oms.signer.redesign`）；无 `INTERNET`、`allowBackup=false`、禁接 Play/ML Kit/上报 SDK；公开档案硬件密钥保护见 [02](docs/02-威胁模型与安全边界.md)。只用 [03](docs/03-架构设计.md#61-rust-直接依赖白名单) 白名单 crate，不手写密码学、不批量 `cargo update`，提交 `Cargo.lock`；依赖变更按 [05](docs/05-开发方法与验收原则.md#21-ai-审批与-ai-操作裁判) 审批。
- **禁令**：Rust 库禁 `println!`/`eprintln!`/`dbg!`/`log::*`、手写 `unsafe`（`oms-ffi` 仅允许 UniFFI 生成）及 `std::net`/`fs`/`process`/`env`；测试助记词、故障注入和夹具不进产品代码，禁止为自动化在产品中增加种子或 PSBT 注入后门；禁真实资产测试；未经授权不初始化/擦写卡或耗尽重试；未知 PIN 不猜测不重试；不绕过 CI 护栏；不以模拟器/向量推断真卡或光学验收。

## 验收与交付

- 检查分级与 `./ci/check-all.sh` 触发条件唯一以[测试与验收](docs/development/测试与验收.md#1-提交前的统一入口)为准，外部裁判见 [05](docs/05-开发方法与验收原则.md)。
- 先读向量、先红后绿、补正反向向量；真卡用例标 `#[ignore]` 显式运行；不对外部输入 `unwrap()`。
- 决策先改文档再改代码；按 [CONTRIBUTING](CONTRIBUTING.md) 同步权威文档并四节交付。文档用中文（头部只写读者，不写日期/版本），代码和注释用英文。
