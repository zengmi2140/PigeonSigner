# 代码导航

> **读者**：按任务定位源码、追踪跨层调用链或审查改动的开发者与 Agent。

本文只维护稳定的模块入口、跨层调用链、生成文件边界与常规构建／护栏脚本位置；具体类与函数用源码搜索定位。模块边界与依赖见 [03](../03-architecture.md)，接口和交易规则见 [04](../04-interfaces.md)。涉及秘密、交易验证或后端时先读 [02](../02-threat-model.md)。

## 1. Android 页面与会话

改界面先看 [UI 设计规范](../design/ui-guidelines.md)，跳转与返回对照[页面流程](../design/page-flow.md)。总路由入口为 [ui/SignerApp.kt](../../../app-android/src/main/java/org/oms/signer/ui/SignerApp.kt)。

| 任务 | 关键入口与跨层链路 |
| --- | --- |
| 启动、离线门禁、前后台与截图保护 | [MainActivity.kt](../../../app-android/src/main/java/org/oms/signer/MainActivity.kt)、[WindowCaptureProtection.kt](../../../app-android/src/main/java/org/oms/signer/WindowCaptureProtection.kt) |
| 通用组件、设置与多语言 | [ui/](../../../app-android/src/main/java/org/oms/signer/ui)（`Theme.kt`、`Components.kt`、`SettingsScreen.kt`）、[i18n/](../../../app-android/src/main/java/org/oms/signer/i18n)（资源规范见[本地化指南](android-localization.md)） |
| 首页、已保存钱包与卡片记录 | `WalletWorkbench.kt` / `WalletDetail.kt` → `WalletProfileHostCoordinator.kt` → `session/WalletProfileRegistry.kt`、`session/CardIdentityRegistry.kt` |
| 跨进程交接与会话控制器 | `SessionHandoff.kt`、`SessionLaunchBridge.kt`、`SessionBackHandler.kt` → [session/](../../../app-android/src/main/java/org/oms/signer/session)（`HostState.kt`、`SessionController.kt`、`SessionRuntime.kt`） |
| 相机扫码、二维码编解码与播放 | [camera/](../../../app-android/src/main/java/org/oms/signer/camera) → [oms-ffi/src/qr.rs](../../../crates/oms-ffi/src/qr.rs) → [oms-core/src/qr/](../../../crates/oms-core/src/qr)；Android 出码与播放见 [qr/](../../../app-android/src/main/java/org/oms/signer/qr) |

## 2. 钱包与交易

**先分清展示问题和判定问题**：界面显示问题查 `ui/transaction/` 与 FFI 返回值；输入归属、找零、费用或签名判定查 `oms-core` 与[交易向量](../../../test-vectors/psbt/README.md)。

| 任务 | 跨层调用链 |
| --- | --- |
| 建档、导出与地址核验 | Android `session/WalletEnrollment.kt` → FFI `public_wallet.rs` / `session.rs` → core [wallet.rs](../../../crates/oms-core/src/wallet.rs) |
| 多签策略与脚本核验 | FFI `session.rs` → core `wallet/multisig.rs`、`wallet/crypto_output.rs`、`psbt/review/multisig.rs` |
| 导入、审核与拒绝原因 | Android `session/SessionTransactions.kt` → FFI `review.rs` → core [flow.rs](../../../crates/oms-core/src/flow.rs)、[psbt/](../../../crates/oms-core/src/psbt)（文案映射见 `session/TransactionMessages.kt`） |
| 确认、贴卡签名、续签与导出 | Android `session/SessionCardAuth.kt` → FFI `signing.rs` / `backend.rs` → core `flow.rs`（独立验签与导出）；界面在 `ui/transaction/` |

## 3. 硬件卡与秘密处理

- **通道层**：Android [card/](../../../app-android/src/main/java/org/oms/signer/card)（`NfcReaderController.kt`、`IsoDepCardChannel.kt`）→ FFI `card.rs` → API [card.rs](../../../crates/oms-signer-api/src/card.rs) / [lib.rs](../../../crates/oms-signer-api/src/lib.rs)。卡族分派总入口为 [oms-ffi/src/card_family/](../../../crates/oms-ffi/src/card_family)。
- **按卡族定位**：

| 操作 | FFI 入口（`crates/oms-ffi/src/`） | [Satochip](../protocols/satochip.md)（`crates/oms-signer-satochip/src/`） | [Keycard](../protocols/keycard.md)（`crates/oms-signer-keycard/src/`） |
| --- | --- | --- | --- |
| 识别与探针 | `card_family/probe.rs` | `profile.rs` | `identify.rs`、`trust.rs` |
| 授权、账户与签名 | `card_family/satochip.rs` / `keycard.rs` | `secure_channel.rs`、`signer.rs` | `secure_channel.rs`、`authorize.rs`、`account.rs`、`signer.rs` |
| 初始化、取熵与写卡 | `initialization.rs` / `keycard_wallet.rs` / `keycard_setup.rs` / `keycard_credentials.rs` | `initialization/` | `setup.rs`、`authorize.rs`、`wallet.rs`、`credentials.rs` |
| 修改 PIN / PUK 解锁 | `card_credentials.rs` | `pin_change.rs` | `credentials.rs` |
| 恢复出厂与核查 | `factory_reset.rs` / `keycard_manage.rs` | `factory_reset.rs` | `reset.rs` |

- **助记词与秘密缓冲**：Android `session/CardInitSeedInput.kt` → FFI `generation.rs` → [oms-card-provisioning/src/](../../../crates/oms-card-provisioning/src)（`import.rs`、`entropy.rs`、`generation.rs`、`worker.rs`）。秘密类型集中在各 crate 的 `secret.rs`。

## 4. 桌面工具、构建与常规脚本

| 任务 | 入口与注意事项 |
| --- | --- |
| 固定构建与复现 | [Dockerfile.android](../../../Dockerfile.android)、[工具链清单](../../../ci/toolchain.json)、[Gradle 校验元数据](../../../app-android/gradle/verification-metadata.xml)、[重建比对](../../../ci/check-reproducible.py)。Linux 入口见[固定环境与可重复构建](reproducible-builds.md) |
| 自动检查 | [基础检查](../../../.github/workflows/checks.yml)、[Rust](../../../.github/workflows/rust.yml)、[Android](../../../.github/workflows/android.yml)，检查范围见[测试与验收](testing.md) |
| Android 包名 | [应用 ID](../../../ci/android-package-id.txt) 为 `com.pigeonsigner.app`，测试包为 `com.pigeonsigner.app.test`。[Gradle](../../../app-android/build.gradle.kts) 中的 Kotlin 命名空间仍为 `org.oms.signer`，源码路径与绑定沿用该名称 |
| CLI 与桌面读卡器 | [oms-cli/src/](../../../crates/oms-cli/src)（`main.rs` 分派命令）；[oms-pcsc](../../../crates/oms-pcsc/src/lib.rs) 仅用于桌面开发，不进手机发布图 |
| Rust 接口与 Kotlin 绑定 | 改 [oms-ffi/src/](../../../crates/oms-ffi/src) 后运行 [scripts/build-android.sh](../../../scripts/build-android.sh) 重新生成并提交 `oms_ffi.kt`，**严禁手改生成文件** |
| 原生库、许可证与夹具 | [app-android/build.gradle.kts](../../../app-android/build.gradle.kts) 注册构建任务；原生库输出到 `app-android/src/main/jniLibs/`，许可证与测试资源在构建目录生成（见[许可证输入](../../../ci/data/licenses/README.md)） |
| 回归测试入口 | Rust：`crates/oms-core/tests/`、`crates/oms-ffi/tests/`（软件替身 [oms-signer-seed-testing](../../../crates/oms-signer-seed-testing/src/lib.rs) 仅用于桌面与测试）。Android：[JVM 检查](../../../app-android/src/test) 与[设备套件](../../../app-android/src/androidTest/java/org/oms/signer/BindingInstrumentation.kt) |

**常规构建与护栏脚本（`ci/`）**（高风险／带副作用脚本提醒见[测试与验收第 5 节](testing.md#5-高风险或带副作用脚本提醒)）：

| 脚本 | 用途 |
| --- | --- |
| `ci/check-all.sh` / `ci/snapshot-test-vectors.sh` | 提交前全量入口，以及 `test-vectors/` 只读快照对比 |
| `ci/check-android.sh` / `ci/check-android-toolchain.py` | Android 绑定、JVM、lint、构建与工具链版本核对（清单：`ci/toolchain.json`） |
| `ci/check-deps.py` / `ci/check-source.sh` / `ci/test-source-guards.py` | 直接依赖白名单与方向、源码安全护栏及其正反向自测 |
| `ci/check-docs.py` / `ci/test-docs.py` | 检查 Markdown 本地链接、章节锚点、脚本路径与关键事实（白名单、语言目录、包名），并用临时 Git 仓库回归测试路径发现与报错行为 |
| `ci/check-localization.py` / `ci/test-localization.py` | 语言资源、硬编码扫描及其正反向自测 |
| `ci/check-package.py` / `ci/test-package-guards.py` / `ci/check-reproducible.py` | 包内容检查、正式签名检查、正反例与可重复构建比对 |
| `ci/regtest-e2e.sh` | 无网络 Bitcoin Core 公开种子签名／续签闭环 |
| `ci/prepare-licenses.py` / `ci/prepare-binding-fixtures.py` / `ci/prepare-qr-fixtures.py` | Gradle 调用的许可证与公开测试资源生成器 |
| `ci/external_fixture_sources.py` / `ci/keycard_fixture_sources.py` / `ci/test-keycard-regtest.py` | 固定来源核对与离线预检回归 |

环境配置见[快速开始](quick-start.md)，验收与检查分级见[测试与验收](testing.md)。
