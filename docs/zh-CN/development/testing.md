# 测试与验收

> **读者**：开发者、审查者、测试人员和发布维护者。

先按[快速开始](quick-start.md)配置固定工具及依赖缓存。本文件是**检查分级、统一入口与验收范围规则的唯一权威来源**；安全性结论与外部裁判规则以 [05](../05-development-principles.md) 为准，已验证范围见[验收证据](testing/evidence.md#兼容性与验证范围)。

## 按任务选择验证入口

| 我正在做什么 | 从哪里开始 |
| --- | --- |
| 纯文档修改（100% 仅改 Markdown） | 核对链接、锚点与格式（见[第 1 节](#1-提交前的统一入口)与[第 2 节](#2-定向反馈)） |
| 修改 Rust 交易核验 | `cargo test --locked -p oms-core`、交易向量及 [05 外部裁判](../05-development-principles.md#3-外部裁判每一条安全性结论都由项目外的工具裁定) |
| 修改 Android 文案 / 语言 | `python3 ci/check-localization.py` 与[界面语言验收](testing/android-device-testing.md#5-界面语言) |
| 修改硬件卡协议 / 后端 | 对应卡族的向量、模拟器与授权真卡范围，见[硬件卡验收](testing/hardware-card-testing.md) |
| 修改秘密生命周期 / 页面 | JVM 检查及[设备生命周期定点](testing/android-device-testing.md#4-页面生命周期与交互定点) |
| 准备公开发布 | 完整 `./ci/check-all.sh` 与[发布验收](testing/release-testing.md)，按改动选择回归，每版核验正式签名包 |
| 交付内部候选包 | 完整 `./ci/check-all.sh` 与[发布验收](testing/release-testing.md#内部测试包交付) |

## 证据与记录

验收结论分三类，不能互相替代：

1. **可自动复现的验证**：`./ci/check-all.sh`、固定向量、regtest 与可重复构建。记录命令、退出码和摘要。
2. **外部工具裁判**：Bitcoin Core、Sparrow、Ian Coleman、pysatochip 等，按 [05 第 3 节](../05-development-principles.md#3-外部裁判每一条安全性结论都由项目外的工具裁定)使用。每次运行的原始输入与输出先写入 `build/`；记录工具版本、命令、关键摘要与结论。原始输出满足以下任一条件时才提交到 `test-vectors/`：被测试、构建或生成器读取；或支撑现行安全结论且他人可用程序重新核验。提交时在所在目录 README 写明用途，并纳入来源清单或摘要。截图、界面记录和操作过程不提交。
3. **人工设备、真卡与光学验证**：记录设备、系统、App、卡片与 Applet 版本及实际步骤；没有记录的项目按未测处理。

本地开发或在 Fork 中验证时，可在本地保留上述记录，无需创建上游 Issue。向上游贡献时，在 PR 或关联 Issue 中提供脱敏后的验证依据与结果，格式见[记录与判断](#4-记录与判断)。仓库中不新增逐任务 Markdown 报告。

## 验收范围规则

本节是新建任务、制定计划、交付候选包和执行验收时的默认规则，适用于后续所有开发任务。

1. **开发期按影响验收**：只验收本次代码改动影响的页面、流程及必要的相邻回归；共用逻辑按实际调用影响选取用例。任务应列明“改动 → 受影响行为 → 检查与裁判”，交付 APK 或提供完整设备脚本均不要求遍历全部页面。
2. **发布按影响回归**。按[发布回归规则](testing/release-testing.md#3-按改动回归与复用证据)直接复用已通过且未受影响的功能证据，只补验受影响或证据不足的范围。每版仍须执行完整机器检查和[公开分发检查](testing/release-testing.md#4-公开分发检查清单)。
3. **物理锁屏默认排除**：开发期不安排需要锁屏／熄屏再人工解锁的验收；仅在完整验收或本次改动涉及锁屏检测、前台条件、生命周期、会话结束／清理链路时纳入相关用例，并说明影响依据。人员不在场时继续其他检查，不能因默认排除的锁屏步骤阻塞任务。
4. **机器护栏继续执行**：独立代码任务提交、母 Issue 收尾及候选交付的 `./ci/check-all.sh`、包体检查及相关外部裁判规则保留；纯文档改动及母 Issue 非收尾子任务分别按[第 1 节](#1-提交前的统一入口)与[第 2 节](#2-定向反馈)执行。软件层的生命周期／清理测试不等于人工锁屏步骤。本规则不修改产品的锁屏清理行为，不跳过或放宽脚本断言。
5. **选择正确入口并如实记录**：定点验收调用现有单项入口，不为执行无关场景调用完整设备脚本；若现有入口无法隔离所需场景，先说明并准备定向执行方案。记录本次通过、相关待测和按本规则不纳入的范围；不纳入的无关项目不作为本任务待办或结项前提，也不记为通过。引用验收证据时注明对应版本和覆盖范围。

## 1. 提交前的统一入口

在仓库根目录运行：

```bash
./ci/check-all.sh
```

**开发过程中的快速反馈**与**提交前必须达到的最低门禁**分开管理。提交前从上到下匹配，首个适用条件决定最低门禁。母 Issue 收尾、负责人要求全量等条件优先，即使最后一次改动仅涉及 Markdown 也适用。

| 改动与任务类型 | 提交前最低门禁 |
| --- | --- |
| **母 Issue 收尾**（最后一个子 Issue 或结项合并） | 完整 `./ci/check-all.sh`。 |
| **构建或交付内部候选 APK、执行[完整设备回归](testing/android-device-testing.md#完整设备入口)、公开发布前或负责人要求全量** | 完整 `./ci/check-all.sh`。 |
| **仅修改 Markdown 文档**（不改代码、脚本、配置、测试向量或生成物） | 运行 `python3 ci/check-docs.py`。核对本地链接、章节锚点、脚本路径与关键事实，另行核实改动的命令参数和规则。 |
| **母 Issue 下的非收尾子 Issue**（未触发全量条件） | 按[第 2 节](#2-定向反馈)运行受影响检查及通用护栏，在交付中注明未跑全量，由母 Issue 收尾补齐。 |
| **其他改动**（含独立代码、脚本、配置或测试向量任务） | 完整 `./ci/check-all.sh`。 |

仅修改源码或脚本中的注释也按所在文件类型检查。UniFFI 导出接口的文档注释可能改变绑定及校验和，须按 FFI 改动核对生成物。修改检查脚本时，另验脚本自身的正反例。

开发期按影响范围执行的设备定点检查本身不触发全量入口；专项用例另有明确前置条件时照其执行。若任务未说明是否属于某个母 Issue 的中间步骤，涉及代码／脚本／配置时默认按独立 Issue 处理。

执行步骤以 `ci/check-all.sh` 为准；全量入口通过后，不必为同一提交再单独重复其中的 Cargo 命令。该脚本只在本地运行，PR 中须提供实际运行结果。

| 入口 | 适用范围 | 不覆盖什么 |
| --- | --- | --- |
| `cargo test --workspace --locked` | Rust 既有向量与软件替身 | 忽略的真卡用例、Android 设备、NFC/光学 |
| `sh ci/regtest-e2e.sh` | 公开测试种子三输入签名、中断续签、Core 最终化及 testmempoolaccept | 手机链路、真实卡片、测试网广播 |
| `sh ci/check-android.sh` | Android 工具链、绑定、JVM、lint、构建与包体护栏 | USB、物理 NFC、二维码实扫 |
| `python3 ci/check-android-device.py --out …` | 单台授权 USB 手机的 Debug/Release 设备回归与 Core、Sparrow 导出裁判 | 测试替身不能证明真实 NFC；不是手机光学往返 |
| `python3 ci/check-reproducible.py --out …` | 两个干净源码目录重建并比较候选未签名 APK | 发布签名、设备与人工验收 |

`ci/check-android-toolchain.py` 按 `ci/toolchain.json` 精确核对工具链版本；JDK 须等于清单中的精确版本，不能只按大版本选择。Gradle 的 `buildRust` 任务把 `ci/toolchain.json` 与 `rust-toolchain.toml` 声明为输入，改动后会重建原生库；新增影响原生构建的固定输入时，同样要加入任务声明。

### GitHub Actions 的检查范围

仓库启用 Actions 后，面向 `main` 的 PR 和推送到 `main` 的提交按以下范围检查。Rust 核心检查和 Android Release 构建也可手动运行。

- [基础检查](../../../.github/workflows/checks.yml)核对工具链声明、文档、Android 本地化与源码规则，并运行护栏及向量来源自测。
- [Rust 核心检查](../../../.github/workflows/rust.yml)在 Rust 工作区、工具链、测试向量、依赖检查脚本或该工作流变更时运行。检查工作区格式、依赖边界和安全公告，执行工作区 Clippy、测试、Keycard 向量来源自测及 BIP86 专用 FFI 测试。每周另运行一次依赖审查。
- [Android Release 构建](../../../.github/workflows/android.yml)在 Android 应用、Rust 工作区、构建脚本、容器定义、测试向量、`ci/` 或该工作流变更时运行。使用 [Docker 固定环境](reproducible-builds.md#1-docker-固定环境)核对绑定，使用与本地相同的 `jvmChecks` 入口，构建未签名 Release APK，运行 lint、包体检查和包体护栏自测，并上传 APK 与检查报告。

Rust 和 Android 任务对比检查前后的测试向量快照，防止测试改写基准。工作流仅使用只读仓库权限。结果只覆盖所列项目，提交前仍按上表选择本地检查。工作流不生成正式签名包，不运行 Bitcoin Core 回归、设备、真卡或相机验收。

摘要检查覆盖 `docs/zh-CN/` 与 `docs/en/` 中的同路径文档，以及根目录的 CONTRIBUTING 和 SECURITY 两组文件。改动中文原文后，更新对应英文译文，核对后将中文文件的 SHA-256 写入英文首行的 `source-sha256` 注释。缺译或原文摘要变化会产生警告。英文文件缺少原文或摘要格式错误会导致检查失败。不要仅更新摘要。

文档脚本还核对中英文 README 的风险提示与导航、各语言政策资源、Gradle 产物名与版本，以及[验收证据](testing/evidence.md)中紧跟“基线”或“提交”的反引号提交号。浅克隆只能校验提交号格式。脚本不判断译文含义、实际签名状态或证据是否适用于新版本。

## 2. 定向反馈

开发过程中快速验证，或**明确属于某个母 Issue 下的非收尾子 Issue（且本次不交付 APK）**时，按改动面运行以下定向检查与通用秒级护栏：

| 改动面 | 必跑定向检查（含通用护栏） | 留待母 Issue 收尾 |
| --- | --- | --- |
| 仅 Markdown 文档 | `python3 ci/check-docs.py`，确认发现数与实际检查数一致 | 是否全量按第 1 节判断 |
| CI 脚本或配置 | 受影响的检查与回归测试（文档检查脚本运行 `python3 ci/test-docs.py` 和 `python3 ci/check-docs.py`），以及 `python3 ci/check-deps.py`、`sh ci/check-source.sh`、`python3 ci/test-source-guards.py` | 其余全量检查 |
| 纯 Rust 改动 | `cargo fmt --all --check`、`cargo clippy --workspace --all-targets --locked -- -D warnings`、受影响 crate 的 `cargo test --locked -p <crate>`，以及 `python3 ci/check-deps.py`、`sh ci/check-source.sh`、`python3 ci/test-source-guards.py` | Android 全量构建、`regtest-e2e.sh` |
| 涉及 FFI / Android | 改了 FFI 时先跑 `sh scripts/build-android.sh --check-bindings`；改了 Android 时**增量**运行受影响的 Gradle `*Checks`（不加 `clean`）；**同时必跑** `python3 ci/check-deps.py`、`sh ci/check-source.sh`、`python3 ci/test-source-guards.py` | `gradle clean`、`assembleRelease`、Android `lint`、包体护栏 |

涉及代码、脚本、配置或测试向量的非收尾子 Issue 省略全量检查时，必须在回复或 Issue/PR 说明中列明母 Issue 编号、定向检查与护栏的实际结果，并注明未运行 `./ci/check-all.sh`，由母 Issue 收尾时补跑。

常用定向命令如下：

```bash
cargo test --locked -p oms-core
cargo test --locked -p oms-ffi
"$OMS_GRADLE" -p app-android --offline --console=plain \
  sessionChecks accountChecks reviewChecks signingChecks lifecycleChecks
```

Android 的 JVM 测试是显式注册的 JavaExec `*Checks` 任务；普通 Gradle `test` 或 `testDebugUnitTest` 不代表这些断言已执行。完整任务清单以 [ci/check-android.sh](../../../ci/check-android.sh) 为准。

测试数据来源见各 `test-vectors/` 子目录 README 与 `sources.json`。新增预期按 05 审批，不使用 OMS 输出生成自己的预期。

## 3. 专项验收

专项文档维护各自的命令、前置条件与证据边界。按改动涉及的范围选入口，范围仍按[验收范围规则](#验收范围规则)取舍，结论按[第 4 节](#4-记录与判断)记录。

| 改动涉及 | 入口 |
| --- | --- |
| 安装与测试包、完整设备回归 | [Android 设备验收第 1 节](testing/android-device-testing.md#1-设备准备与完整回归) |
| 单签／多签账户、签名导出与 Core、Sparrow 裁判 | [Android 设备验收第 2 节](testing/android-device-testing.md#2-单签多签与导出裁判) |
| 卡片初始化、重置、Keycard 设置等 `:session` 页面 | [Android 设备验收第 3 节](testing/android-device-testing.md#3-卡片流程与会话进程套件) |
| 开屏须知、钱包、审核、PIN、生命周期与跨进程返回 | [Android 设备验收第 4 节](testing/android-device-testing.md#4-页面生命周期与交互定点) |
| 界面文案与语言切换 | [Android 设备验收第 5 节](testing/android-device-testing.md#5-界面语言) |
| 秘密页面的截图保护 | [Android 设备验收第 6 节](testing/android-device-testing.md#6-页面截图保护) |
| 桌面真卡、凭据准备、手机物理光学 | [硬件卡验收第 1 节](testing/hardware-card-testing.md#1-真卡与物理光学) |
| Satochip 协议、初始化、重置、熵混合与模拟器 | [硬件卡验收第 2 节](testing/hardware-card-testing.md#2-satochip-双版本验收入口) |
| Keycard 来源、向量、桌面探针、签名与钱包设置 | [硬件卡验收第 3 节](testing/hardware-card-testing.md#3-keycard-固定来源入口) |
| 内部候选包与可重复构建 | [可重复构建](testing/release-testing.md#1-构建产物与可重复构建)、[内部测试包交付](testing/release-testing.md#内部测试包交付) |
| 正式签名与公开发布 | [发布验收第 2–4 节](testing/release-testing.md#2-正式-apk-签名检查) |

## 4. 记录与判断

Android 真机定点结果按设备、系统、构建类型和实际用例分别记录。区分窗口标志与系统实际截屏、离线状态夹具与真实网络变化、相机开关与二维码实扫。会话断言通过但进程退出或语言恢复失败时，记录各环节结果，整项保留待复验。要求完整设备回归时，不能以定点通过代替。

档案验收分别标明使用应用原库还是隔离目录、系统认证还是测试替身、应用密钥还是临时密钥。记录熄屏时应用密码保护是否开启、是否有已保存钱包，以及解锁手机后应用是否再次要求认证。非空保护拒绝写入时，只记录保护检查生效，新增和后续读写仍待测。隔离档案的迁移、重建不覆盖旧版安装升级和应用内确认重建。操作步骤见 [档案存储与系统认证](testing/android-device-testing.md#档案存储与系统认证)。

实测记录见[验收证据](testing/evidence.md)，复核入口见 [Android 设备验收](testing/android-device-testing.md)。复用证据时核对相关代码与测试条件是否变化。

向上游贡献时，PR 或关联 Issue 使用 [CONTRIBUTING](../../../CONTRIBUTING.zh-CN.md#4-提交审查与交接) 四节格式，记录命令及退出结果、源码提交和工作区差异、相关公开向量、设备/卡/工具版本、包摘要、未跑项与已知限制。未完成的检查保留待测，按任务验收条件判断是否能交付；不能省略相关设备验收后声称完整功能通过。

**通用证据边界**：软件替身、脚本卡、模拟器和固定向量只证明各自覆盖的软件范围，不证明实体 NFC、手机光学往返或实体卡行为。这些须在设备和实体卡上另行记录，未记录即待测。初始化、擦卡、PIN 输入和其他真卡操作只在负责人对目标卡与具体操作明确授权后执行。

签名裁判边界见 [PSBT 向量说明](../../../test-vectors/psbt/README.md#signature-verification-vectors)：Sparrow 接受等价 high-S，不能证明 low-S；单文件验收保留未最终化表示，交易执行由 regtest 闭环裁定。

`cargo deny` 既有重复传递依赖或未命中 allowance 警告与失败分别记录；新增警告先查原因，不修改护栏压低门槛。所有测试限无真实资金；测试网广播需负责人另行授权。

## 5. 高风险或带副作用脚本提醒

常规构建、护栏与夹具脚本的用途见 `ci/` 源码及[代码导航](code-navigation.md#4-桌面工具构建与常规脚本)。以下脚本会**改写固定测试资产、安装/强停手机 APK 或接触真实硬件卡**，执行前须核对参数与授权范围：

| 脚本 | 副作用与使用边界 |
| --- | --- |
| `ci/regtest-single-sig.py` | **改写仓库文件**：覆写 `test-vectors/bip/single-sig-accounts.json` 与 `test-vectors/psbt/single-sig-core.json`；常规回归勿跑，重生成须按 05 审批 |
| `ci/check-android-device.py` | 会安装或替换授权 USB 手机上的产品与测试 APK，结束时 force-stop 产品进程 |
| `ci/check-card-exports.py` | 经临时 ADB 本地套接字驱动宿主机 Satochip 0.16 模拟卡并操作授权设备 |
| `ci/satochip-regtest-e2e.py` / `ci/satochip-reference.py` | 接触授权专用 Satochip 测试卡；不初始化卡、不猜 PIN，PIN 仅经私有管道 |
| `ci/keycard-regtest-e2e.py` | 接触授权专用 Keycard 测试卡。每次使用独立 `--out`，按[已授权场景](testing/hardware-card-testing.md#keycard-签名与离线裁判)指定 `--case`，省略时默认跑全部用例。PIN 仅经 pty 隐藏输入 |
| `ci/inspect-satochip-status.java` | ACR39U/Satochip `SELECT` 与 `GET STATUS` 只读探针；需授权读卡器与卡 |
