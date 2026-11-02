# Android 界面重设计实施计划

> **读者**：项目负责人、领取界面重设计任务的开发者与验收者。

本文是任务拆分和执行交接，不代表功能已经实现或验收。参考[讨论稿](界面重设计讨论稿.md)及[页面原型](Pigeon-APP页面原型.html)；这两个文件当前在本工作区，未提交时不能假设其他执行者能从 GitHub 获取。下文任务正文已包含必要行为；视觉稿需在负责人允许且可用的交付路径中传递。现行行为、安全边界及裁判仍以 [02](../02-威胁模型与安全边界.md)、[04](../04-接口与规范.md)、[06](../06-当前状态与待办.md) 和[测试与验收](../development/测试与验收.md)为准。

## 范围与不可变条件

- 改造现有 Android 页面、动效、文案、导航及明确选择的网络和助记词交互；不新增 Keycard、协议 0.16、多签或其他后端能力，不改变 `oms-core` 交易安全策略、Signer 契约及后端信任边界。
- 种子输入、卡片与 PIN、授权/续签、取消及迟到回调遵循现有清理规则；签名前由 core 核对后端账户，签名逐条独立验签。二维码保留静区及整数像素绘制。
- 参考稿的「稳定生产版本」「兼容性最佳」「Applet 固件版本」仅是视觉讨论原文，不得作为事实直接写入产品；应用文案按协议 0.12 / Applet 0.5 和实际证据准确表述，若负责人要求另一表述先核对事实。
- 首页网络选择和隐藏会话内网络切换已经过负责人讨论；先形成拟议行为与风险记录，再在实现变更中同步 04、页面流程等权威文档。设计讨论稿不是现行规范。任何超出现有安全边界的方案应停下来报告，不为满足设计而放宽护栏。
- 原型图仅为示意，非可扫描二维码、设备行为或通过验收的证据；允许无硬件时继续软件开发，但对应物理验收不得记为通过。

## 任务拆分

任务分为**开发工作 R1–R9（无需 USB 手机或贴卡）**与**USB 手机验收 A1–A4（集中到软件候选包准备后）**。开发期保留定向自动化测试和提交前完整护栏；开发 Issue 达标只代表软件范围，手机、真卡和光学证据须由独立验收 Issue 分别记录。

任务总览：重设计总览。子任务为 R1、R2、R3、R4、R5、R6、R7、R8、R9。手机验收分别为 A1（USB 自动回归）、A2（视觉与生命周期）、A3（二维码光学）及 A4（NFC 真卡）。依赖和任务状态以各 Issue 为准。

| 编号 | 工作与行为 | 主要文件入口 | 定向验证与验收 |
| --- | --- | --- | --- |
| R1 | 明确网络冻结、返回、助记词受控展示/按位修改和校验失败清理的设计；将现行规范变化与实现提交绑定。输出零化、临时副本、语义树和异步失焦处理合同，不假定上游副本清零。 | `docs/02-威胁模型与安全边界.md`、`docs/04-接口与规范.md`、`docs/design/页面流程.md`、`docs/reports/审批记录.md`；先研究 `crates/oms-signer-seed/src/{secret,import}.rs`、`crates/oms-ffi/src/{session,initialization}.rs` | 核对现有 BIP39 向量、正反例和生命周期；记录拟改接口、所有权、清理时机、状态转换及必要人工决定。仅讨论稿不能替代规范同步。 |
| R2 | 统一暖纸、深蓝、航空邮政细节、按钮、排版、导航栏与减少动效；改造公共组件，不改变安全规则。 | `app-android/src/main/java/org/oms/signer/ui/Components.kt`、`SignerApp.kt` | Android 定向检查及无需手机的预览；实际竖屏可读性、小屏/字体放大、触控和减少动效按计划验收；无新的联网字体或不必要依赖。 |
| R3 | 首页默认 Signet、主网切换、卡片与版本入口（Keycard/0.16 不可用）；将网络冻结并贯穿种子、卡片首次授权/重试、账户、初始化读回；结束会话后回入口且不持久化。 | `ui/SignerApp.kt`、`session/SessionController.kt`、`session/CardInitFlow.kt`、`ui/WalletScreens.kt` 及对应文档/测试 | `sessionChecks accountChecks cardIdentityChecks cardInitChecks lifecycleChecks`；覆盖两模式/两网络、失败重试、账户更改、导出/地址/审核一致性；主网初始化读回需要独立向量与对应硬件证据。 |
| R4 | 两个导入入口统一 12/24 词切换、编号与受控显示、任意词修改、完整输入后确认再校验；失败清空；不改变新生成备份的全量重输校验。 | `crates/oms-signer-seed/src/{secret,import}.rs`、`crates/oms-ffi/src/{session,initialization}.rs`、`app-android/src/main/java/org/oms/signer/{session/SessionController.kt,session/CardInitFlow.kt,ui/SeedScreens.kt,ui/CardInitScreens.kt}`、生成绑定 | `cargo test --locked -p oms-signer-seed`、`cargo test --locked -p oms-ffi`、`sh scripts/build-android.sh --check-bindings`，以及 `inputChecks sessionChecks cardInitChecks lifecycleChecks`；覆盖两入口、索引边界、校验失败、清空/切换词数、秘密语义与失焦。由 R1 合同约束；不可让秘密进入 String、可恢复 UI、日志/语义树。 |
| R5 | 重排初始化、贴卡 PIN、风险确认、备份、读回、重置和中断提示；保留两段会话、完整备份复核、五轮移卡、主动继续和只读核实。 | `ui/CardInitScreens.kt`、`ui/CardResetScreens.kt`、`ui/CardScreens.kt`、`session/CardInitFlow.kt`、`session/CardResetFlow.kt` | `cardInitChecks cardResetChecks pinChecks cardIdentityChecks cardErrorChecks lifecycleChecks`，手机 `CardInitUiChecks`/`CardResetUiChecks` 留待后续验收，真实 NFC/真卡留待后续验收；真卡 SETUP/写种子/重置不可因 Issue 自动授权。关联但不自动处理暂缓的。 |
| R6 | 钱包首页、账户、收款/找零列表、单地址二维码与查找结果统一新风格；保留账户导出和当前钱包身份。 | `ui/WalletScreens.kt`、`session/SessionController.kt`、账户相关测试 | `accountChecks sessionChecks`；设备 `AccountUiChecks` 留待后续验收，真实手机视觉留待后续验收；验证当前网络、路径、账户、地址查找范围、错误和返回；找不到不称一定不属于钱包。 |
| R7 | 审核页保留所有付款、找零、完整地址、OP_RETURN、金额、费用和 core 警告；长内容滚到底启用确认，一屏可见直接启用，同笔交易逐字核对返回保留位置，变化必须重新审核；取消需明确。 | `ui/transaction/ReviewScreen.kt`、`ui/SignerApp.kt`、`session/SessionController.kt`、`transaction/SigningScreen.kt` | `reviewChecks signingChecks lifecycleChecks`；设备 `ReviewUiChecks`/`SigningUiChecks` 留待后续验收；多输出、长内容、警告、找零、零滚动/长滚动、返回、交易替换和取消的正反例；不能把滚动视为已理解或改变 core 结论。 |
| R8 | 种子/交易/地址扫描及账户、地址、已签交易二维码统一信封；保留准确的进度、重扫提示、密度、速度、暂停与静区，不展示虚构接收进度。 | `ui/SignerApp.kt`、`ui/WalletScreens.kt`、`ui/transaction/SignedQrScreen.kt`、`qr/QrPlayer.kt`、`qr/QrImage.kt` | `qrChecks cameraChecks accountChecks`，用无需手机的软件测试检查编码与状态； 验设备， 用无资金测试钱包做相机实扫、Sparrow 往返、静区/不同密度速度光学验证；未测大容量不得推断通过。 |
| R9 | 无需 USB 手机的软件集成回归、外部软件裁判、候选包与设备验收交接。 | `ci/check-all.sh`、`docs/development/测试与验收.md`、`docs/reports/` | `./ci/check-all.sh`；为手机验收按指南准备候选、执行可重复构建并记录摘要；冻结源码、APK 与工具信息交给 后续阶段。 |

路径以仓库根目录为准。以上涉及多个 Kotlin 页面、控制器、Rust/FFI、生成绑定、测试和文档，超过 8 个文件；实施前再次核对源码漂移。

R1 的交付见[网络与助记词重设计安全合同](网络与助记词重设计安全合同.md)；R3、R4、R5 按其第 2–5 节实施，第 6 节待负责人确认的事项未定前不实施依赖部分。

## 依赖与交付

R1 是会话/秘密设计和文档先行的前置；R2 可在不改变规则的前提下并行。R3、R4、R5、R6、R7、R8 各自以已落地的前置和现行行为为基线，小步交付，不得依赖未来任务来修复本任务造成的功能缺口。R5 中主网读回与 R3 协调；R9 完成软件集成并固定候选后， 负责 USB 自动设备回归，后续阶段 分别负责手机视觉/生命周期、二维码光学及 NFC 真卡。人工条件只阻塞对应验收； 总体验收等待各项结果。每批交付都保留可用路径和既有安全检查，报告机器、人工和外部裁判各自范围。

开发使用已有本机工具及已锁定依赖，不预设新增凭据或第三方服务。新增/升级依赖按 03/05 执行；真实手机安装替换、真卡写入/恢复出厂、测试网广播按 CONTRIBUTING 及明确授权执行。后续如需回退，用版本控制回退对应代码与文档变更；不会修改或迁移已持久化钱包数据，卡上实际写入或重置不可由软件回退。
