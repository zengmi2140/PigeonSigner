# Android 设备验收

> **读者**：执行 Android 模拟器与设备验收的协作者与 Agent。

核对入口、分支与返回位置时查[页面流程](../../design/页面流程.md)，检查布局、控件和反馈时查 [UI 设计规范](../../design/UI设计规范.md)。

本文件收录 Android 设备准备、完整设备回归、页面、生命周期、界面语言与截图保护的定点入口。按执行环境分为四类，切勿混淆：

| 类型 | 是否需要手机 | 副作用 | 入口 |
| --- | --- | --- | --- |
| 软件与模拟器向量回归 | 否 | 只读 | 第 2 节软件回归、第 5 节 JVM 资源检查 |
| 夹具与向量重生成 | 否 | **改写 `test-vectors/` 文件**，须先按 05 审批 | 第 2 节「重新生成单签固定测试资产」「外部裁判与夹具」 |
| 真机／Android 模拟器自动化 | 是（授权 USB / 模拟器） | 安装或替换产品与测试 APK、结束时 force-stop | 第 1、2、3、4 节 `check-*` 与 `am instrument` |
| 人工界面走查 | 是（隔离 Debug 测试安装） | 确认测试安装用前须知、无真卡操作 | 第 5 节「页面语言走查」 |

入口按[验收范围规则](../测试与验收.md#验收范围规则)选择；全量检查与定点检查的关系按[统一入口](../测试与验收.md#1-提交前的统一入口)执行，专项用例注明的前置条件仍然有效。卡片向量、模拟卡与真卡入口见[硬件卡验收](硬件卡验收.md)；候选包、5 种构建产物与发布前矩阵见[发布验收](发布验收.md)。测试替身的证据边界见[主指南第 4 节](../测试与验收.md#4-记录与判断)。

设备证据记录设备、系统、应用版本、实际命令与未覆盖范围。除另行说明外，`am instrument` 入口都在离线、无真实资金的 Debug 测试安装上运行，使用与产品 APK 匹配的测试 APK，并只使用公开夹具。下文命令中的 `$RUNNER` 为：

```sh
RUNNER=org.oms.signer.test/org.oms.signer.BindingInstrumentation
```

## 1. 设备准备与完整回归

### 安装与测试包约定

只安装 Pigeon Signer：包名由 `ci/android-package-id.txt` 配置为 `org.oms.signer`，测试包为 `org.oms.signer.test`。设备脚本读取该配置，安装前校验产品包、测试包及 instrumentation 目标。

内部设备测试使用 `-Poms.releaseTest=true assembleRelease`：开发机调试密钥签名，版本带 `-release-test` 后缀，加载独立的测试保留规则。普通 `assembleRelease` 生成未签名候选，加载产品保留规则。安装前记录两个 APK 的 SHA-256，核对清单仅差版本后缀，并比对除签名、DEX 和 R8 基准配置文件以外的 ZIP 内容。签名不一致时先确认原因，避免误卸载当前产品。版本切换不迁移秘密或钱包状态。

### 完整设备入口

- **何时运行**：发布前完整回归或负责人要求时。开发期按改动选单项入口，用软件状态机检查覆盖组合分支，并复用绑定到明确源码和 APK 的既有证据。
- **前置**：负责人授权、无真实资金的开发手机，恰有一台已授权 USB 设备；开启飞行模式，关闭 Wi-Fi 和蓝牙，预先完成首次相机权限等准备；已准备[脚本卡签名导出](#脚本卡签名导出)所需的宿主机工具。脚本会安装或替换产品及测试 APK，结束时 force-stop 产品进程。首次运行需联网缓存测试 APK：

  ```bash
  "$OMS_GRADLE" -p app-android --console=plain assembleDebugAndroidTest
  "$OMS_GRADLE" -p app-android --console=plain \
    -Poms.releaseTest=true assembleRelease assembleReleaseAndroidTest
  ```

- **命令**：先重建普通未签名候选。

  ```bash
  sh ci/check-android.sh
  adb devices
  python3 ci/check-android-device.py --out build/reports/device
  ```

- **覆盖**：绑定、卡片错误映射、相机、账户与审核、签名导出、`singlesig` 3（Taproot 默认账户）、多签、`keycardwallet`、`keycardcredentials`、`keycardunknown`、`keycardmanage` 0–2 以及生命周期。`singlesig` 其余用例与 `keycardregistry`、`keycardsetup`、`keycardentropy` 按改动范围单独运行。
- **不能证明**：设备缺失或未授权即失败，不能记作跳过后通过。`ci/test-android-bindings.sh` 只做较窄的绑定检查，不能代替本入口。

## 2. 单签、多签与导出裁判

**最终完整门禁与可重复构建记录（Seeker，Android 16 / API 36）**

基于基线 `5940598`（测试侧修复提交 `551fd8d` 及 `keycardregistry` 主进程迁移提交 `9c6cc1f` 均不改动产品源码）：

- `./ci/check-all.sh`（全部 Rust 检查、Clippy、测试、`cargo deny`、依赖与源码规则、本地化、文档、`regtest-e2e.sh` 与 `ci/check-android.sh`）通过。
- `ci/check-reproducible.py` 两次独立干净重建与未签名候选 APK 逐字节一致，SHA-256 为 `99a45c155975248e8018a3978cf880fce7bd3786c5f0ca5e45f565de67332bb8`。
- Seeker Debug 与内部 Release Test 完整真机门禁全部通过（双变体各 24 项套件 + 56 项 `lifecycle` 含物理 `screen-off` + 7 项 `check-card-exports`），另通过 `keycardsetup 0`（Release）与主进程 `keycardregistry 0`（Debug 与 Release，保留设备已有卡片）。原始日志归档于验收机 `build/reports/final-acceptance-bf651c1/`。

**Seeker 实测记录（Android 16 / API 36，内部 Release Test）**

此前已通过 `singlesig 0`（P2PKH）。在代码基线 `3ab429d` 上补验以下 12 项，全部通过。

| 入口 | 项数 | 已验证范围 |
| --- | ---: | --- |
| `ci/check-host-process.py singlesig` 逐项运行 1–4 | 4 | P2SH-P2WPKH、P2WPKH、P2TR DEFAULT 和 ALL 的账户导出、收款与找零核对、审核到贴卡确认、二维码编解码往返 |
| `ci/check-host-process.py multisig 0` | 1 | 多签账户、策略确认、地址、交易审核到贴卡确认 |
| `ci/check-card-exports.py` | 7 | 真机经 ADB 连接宿主机 Satochip 0.16 模拟卡。单输入和双输入导出通过离线 Bitcoin Core 合并、分析与最终化检查。五种单签各用三个输入，导出通过 Sparrow 和 Core 核验。损坏签名及未签名替换样本均被拒绝 |

**可复用的桌面证据**。A 卡 Satochip 0.12 和 Keycard、B 卡 Satochip 0.16 的 [PC/SC 真卡签名记录](硬件卡验收.md#桌面真卡实测记录)已覆盖两版 Satochip 的 BIP84、B 卡和 Keycard 的 BIP86，以及 Keycard 原生 P2WSH 双签。A 卡已分别选中过两个 Applet，Keycard 续签通过脚本模拟中断。负责人已确认手机断卡续签和换卡拒签通过，跳过读卡器专项，不再为这些手机结论安排桌面复测。

**手机真卡人工实测已通过**。负责人确认 Seeker 与 Sparrow 完成四笔交易。A 卡分别选择 Satochip 0.12 完成 P2WPKH 单签、选择 Keycard 完成 P2TR 断卡续签和原生 P2WSH 2-of-2 多签。B 卡 Satochip 0.16 完成 P2TR 断卡续签。贴错卡拒签、取消授权后重新开始均通过。详见[手机贴卡人工验收记录](硬件卡验收.md#手机贴卡人工验收记录)。上表自动化日志中的 `multi` 仅指双输入交易，手机多签结论来自人工实测。

**补充人工实测通过**。负责人用 A 卡 Satochip 0.12 在多输入签名途中移卡，重贴同卡后完成续签。另确认双 Applet 卡凭据管理能正确选中 Satochip 和 Keycard，测试卡修改 PIN 后可重新识别并签名。真卡 PUK 解锁按负责人决定跳过。异常恢复的自动化覆盖及实测边界见[硬件卡验收](硬件卡验收.md#手机贴卡人工验收记录)。

**Keycard 手机开卡已通过**。负责人确认使用手机和实体 Keycard 完成开卡且结果正常。

**手机 NFC 身份核对已通过**。负责人确认「核验其他卡」正常。两版 Satochip 已用模拟 Applet 检查已登记与未登记卡的只读核验、设置后记卡和续签错卡后的 PIN 清理。首贴、换卡和写卡前的命令检查见[身份核对记录](硬件卡验收.md#手机-nfc-身份核对)。未做真机抓包，当前内部范围不再单独安排。

**备份恢复已通过**。负责人已手动完成跨卡型备份恢复，无需重复写卡。其他专项统一见[当前待验清单](../../06-当前状态与待办.md#当前待验清单)。

单签账户合同见 04 第 3.4 节，向量来源与摘要见 `test-vectors/bip/single-sig-sources.json`。

**无需手机的只读软件回归**：

```bash
sh ci/satochip-sim/build-v016.sh check
OMS_REFERENCE_PYTHON="${OMS_REFERENCE_PYTHON:-python3}" \
OMS_SATOCHIP_SIM_CLASSPATH="$(cat /tmp/pigeon-satochip-sim/classpath.txt)" \
  cargo test --locked -p oms-cli --bin oms-cli simulator_single_sig_types -- --ignored --nocapture
OMS_REFERENCE_PYTHON="${OMS_REFERENCE_PYTHON:-python3}" \
OMS_SATOCHIP_SIM_CLASSPATH="$(cat /tmp/pigeon-satochip-sim/classpath-v016.txt)" \
  cargo test --locked -p oms-cli --bin oms-cli simulator_v016_single_sig_types -- --ignored --nocapture
```

**重新生成单签固定测试资产**（会改写仓库文件，常规回归不要运行）：

> 以下脚本会直接覆写 `test-vectors/bip/single-sig-accounts.json` 与 `test-vectors/psbt/single-sig-core.json`。确需重生成时，先按 [05 第 2.1 节](../../05-开发方法与验收原则.md#21-依赖与测试向量的来源审批)履行审批，运行后复核并同步更新 `accounts_sha256`。

```bash
python3 ci/regtest-single-sig.py
```

Core 入口用固定外部 bitcoinjs 生成账户，由 Core 派生地址并构造交易，OMS 只作为被测签名器；裁判节点全部禁网。Core、Sparrow 与 Ian Coleman 的期望版本取自 `ci/toolchain.json` 的 `judges.*`，各入口在创建输出或启动节点前核对，实际工具版本按输出原样记录。签名输出是验收证据，不作为预期签名字节。

0.16 的固定 jCardSim/BC 组合不接受 exponent=2 的 RSA 平方引擎。模拟器桥在原引擎不可用时注入仅桌面的适配，不改 Applet 或产品实现，Schnorr 签名另由固定 BIP340 参考核对；原引擎不可用、适配与真卡结论分别记录。

设备定点按账户类型（0.12 三类、0.16 四类及策略不可用）→ 账户导出（Sparrow 核对脚本、origin、深度、父指纹与地址）→ 收款/找零核验 → 交易审核 → 签名回传与 Core 裁判选择，另含账户切换失效、取消及掉卡续签。初始化、擦卡与物理锁屏不纳入。

- `python3 ci/check-host-process.py singlesig <0..4>`：已安装匹配的产品与测试 APK 后，检查三类 ECDSA 和 Taproot DEFAULT/ALL 从公开账户、审单到贴卡页及取消返回。
- `python3 ci/check-single-sig-device-exports.py --out build/single-sig-exports <设备日志…>`：用安装的 Sparrow 库和禁网 Core 裁判实际导出的签名、损坏反例、UR 元数据与最终化。只检查版本门不等于导出裁判通过。

### 脚本卡签名导出

- **前置**：宿主机运行一次 `sh ci/satochip-sim/build-v016.sh`，准备固定版本的 jCardSim 与 Satochip 0.16 Applet；安装匹配的产品与测试 APK；准备上述 Core、Sparrow 和 JDK 17。
- **命令**：

  ```bash
  python3 ci/check-card-exports.py --serial <adb序列号> --out build/card-exports
  ```

- **覆盖**：每个用例新建一张宿主机模拟卡，测试 APK 的 `CardChannel` 经临时 ADB 本地套接字传递 APDU。检查错 PIN、取消授权与签完后的 PIN 清除，仅在 `signWithCard` 返回 `EXPORT` 后读取 `signedPsbt()`。同次运行的单输入、双输入（日志中称 `multi`）及五种单签日志交给对应裁判，并用原始未签名 PSBT 替换导出字段检查拒绝。
- **不能证明**：多签钱包流程。

### 多签定点

安装匹配的产品与测试 APK 后，运行 `python3 ci/check-host-process.py multisig 0` 检查多签页面与会话退出。按改动范围核对完整描述符确认、未导入描述符的风险确认与有限验证、切换配置使旧交易失效、错误配置拒绝及已有签名保留。

### 外部裁判与夹具

**副作用与边界**：以下 `regtest-multisig.py`、`generate-m6-multi.py` 等生成脚本会写入夹具或向量文件，常规回归复用现有夹具即可，无需重生成；确需重生成须先按 [05 第 2.1 节](../../05-开发方法与验收原则.md#21-依赖与测试向量的来源审批)审批。

- 多签交易按[受限多签向量](../../../test-vectors/psbt/README.md#受限多签向量)运行 `python3 ci/regtest-multisig.py`，由禁网 Bitcoin Core 生成并裁定交易。
- 单签双输入联调按[双输入夹具说明](../../../test-vectors/psbt/signet-integration/README.md#m6-双输入人工联调夹具)使用 `generate-m6-multi.py` 生成交易，用 `judge-m6-result.py` 核验签名回传结果。
- 公开账户与地址按[二维码向量说明](../../../test-vectors/qr/README.md#准备与打包)使用 `test-vectors/qr/check-native-core.py` 在隔离禁网的 Core 节点上交叉核对。

## 3. 卡片流程与会话进程套件

卡片初始化、重置、签名与 Keycard 设置页面运行在 `:session` 进程。设备检查让同一个 `BindingInstrumentation` 同时跑在两个进程（测试 APK 声明 `android:targetProcesses="*"`）：入口实例启动首页并交出一次性交接，会话实例驱动真实页面，把结论写入应用私有目录的 `*-status.txt`，再按产品的正常结束路径退出进程。`am instrument` 因此以进程退出收尾，判据是 `INSTRUMENTATION_STATUS: <套件>_checks=PASS…` 与 `ready=<套件>`。

- **命令**：`python3 ci/check-host-process.py <套件> [start_case]`，默认 `start_case` 为 0。默认走 USB，`OMS_ADB_SERIAL` 可指定设备或模拟器。直接调用时示例：

  ```bash
  adb -e shell am instrument -w -e suite cardinit -e start_case 0 -e capture_ui true "$RUNNER"
  ```

- **前置**：已安装匹配的 Debug 产品与测试 APK。

| 套件 | 交接动作 | `start_case` | 覆盖 |
| --- | --- | --- | --- |
| `exit`、`background` | 公开夹具临时钱包 | — | 检查首页和卡片工具后，在独立会话的临时钱包退出确认页点击退出或退至后台，核对进程退出和语言恢复 |
| `cardinit` | 初始化会话 | 0 生成、1 导入、2–6 Satochip 0.16 | 2–4 卡熵已取得、关闭回退与获取失败重试，5 首贴用两次握手识别未登记的 0.12 脚本卡，再拒绝换入的 0.16 卡，6 取得卡熵后返回结束进程 |
| `cardreset` | `CARD_RESET` | 0–3 | 0.12 五轮与结果未知只读核对、通知栏失焦撤销授权并保留页面（2）、0.16 一次贴卡（3） |
| `signing` | `PROFILE_CARD` | 0 单签、1 多签 | 交易审核与贴卡确认门禁 |
| `singlesig` | `PROFILE_CARD` | 0–4 | P2PKH、P2SH-P2WPKH、P2WPKH、BIP86 P2TR DEFAULT／ALL |
| `multisig` | `PROFILE_CARD` | — | 多签审核与贴卡入口 |
| `review` | `PROFILE_CARD`（主网） | — | 审核页；地址详情返回以同一交易、地址仍可见、确认门禁不变为准，不比对节点像素位置 |
| `camera`／`account` | `PROFILE_CARD`（Signet） | — | 相机与账户页面；账户套件核对扫码匹配收款与找零地址时的提示 |
| `keycardregistry` | 主进程「我的卡片」 | — | 主进程运行：登记列表、详情、关联钱包守卫下的本地移除与未完成标记拒绝，保留设备已有卡片 |
| `keycardsetup` | `KEYCARD_SETUP` | — | 身份写入风险提示、写前确认与脚本卡拒绝 |
| `keycardcredentials` | `KEYCARD_MANAGE` | — | PIN／PUK 风险页、两次键盘、PUK 抄写、核对结果与错卡拒绝 |
| `keycardwallet` | `KEYCARD_MANAGE` | — | 备份入口、指纹、6 位 PIN、写入页与错卡拒绝；完成页由 `cardinitfinish` 检查 |
| `keycardunknown` | `KEYCARD_SIGN` | — | 首贴风险说明、独立钱包资料页、登记匹配、账户选择与 PIN；取消首贴后会话结束 |
| `keycardmanage` | `KEYCARD_MANAGE`／`KEYCARD_RESET` | 0–2 | 0 管理入口与无身份页，1 已识别身份与「使用已有钱包」且无登记确认或恢复出厂快捷入口，2 直接重置入口与确认页 |
| `keycardentropy` | `KEYCARD_MANAGE` | — | 卡内取熵页面 |

`keycardunknown` 与 `keycardentropy` 由脚本自动附加 `capture_ui=true`。会话套件不经过首页菜单：入口菜单由 `entryui`／`startupui` 覆盖，`entryui` 只检查入口菜单、卡片动作顺序、NFC 不可用状态和身份管理可见性；Satochip 识别页状态机由 `cardIdentityChecks` 覆盖。

`cardinit 0` 包含回看、故意输错最后一词和完整重考。入口进程最多等待 600 秒接收会话结果，完整设备脚本给这个用例预留 660 秒，包含进程退出与语言恢复。单独运行 `python3 ci/check-host-process.py cardinit 0` 时避免用更短的外层超时截断操作。用 `python3 ci/check-host-process.py cardinit 5` 复验换卡拒绝，分别核对首贴进入 PIN 页和再次贴卡提示版本不匹配。

普通功能套件在入口进程启动页面前统一选用英文，会话进程沿用该选择。界面断言从字符串和复数资源读取，动态无障碍文案按资源参数格式化。测试结束或断言失败时恢复原有的应用语言，保留“跟随系统”与显式选择的区别。会话套件、权限检查、生命周期用例和会主动结束进程的 `host` 用例请通过 `ci/check-host-process.py` 和 `ci/check-product-lifecycle.py` 执行。这两个脚本为每次运行生成专属语言检查点，在进程退出、崩溃、断言失败或超时后停止应用并恢复该检查点。测试进程未启动时不会读取旧检查点；恢复失败会报告，原测试错误仍保留。

直接替换 Compose 页面后，动态内容先等待无障碍树稳定，再检查旧页面中应消失的字段。

`cardinitfinish` 在入口进程直接驱动首页控制器（会话进程退出会结束 instrumentation），检查仅初始化完成显示完成页、返回首页及再次进入添加钱包。完成标志由 `cardInitChecks` 覆盖，取消路径的跨进程返回由 `ci/check-initialization-return.py` 覆盖；该套件使用合成读回结果，成功路径的跨进程联动与实际卡片读回另行验收。

相关 JVM 定向检查：

- `"$OMS_GRADLE" -p app-android --offline cardInitChecks`：初始化后清理（公开助记词移出 Rust 备份条目、显示缓冲归零、旧待用 PIN 在发卡片命令前被拒绝、失去前台退出）和助记词回看与重新核对（0.12、0.16 与 Keycard 共享状态机）。
- `nfcChecks`：新 NFC 连接在交付 Rust 前把 `IsoDep` 超时设为应用层默认等待的 10 秒，显式设置仍可覆盖。实体卡初始化须在授权测试卡上单独验证。
- `keycardRegistryChecks`：Keycard 自刷身份（实际 FFI、脚本卡与 OpenSSL 握手）、PIN／PUK 设置与钱包设置（测试替身）的状态机。固定向量来源见 [`test-vectors/keycard/`](../../../test-vectors/keycard/README.md#自刷身份写入向量)。

## 4. 页面、生命周期与交互定点

### 开屏须知

```sh
adb shell am instrument -w -e suite startupui "$RUNNER"
```

先满足设备离线前置条件。只检查开屏标题居中、主按钮在退出按钮上方、阅读门禁、说明页返回及确认，不进入助记词、真卡或交易流程。小屏／大字号覆盖滚动解锁，内容可一次显示的尺寸覆盖直接确认；退出进程另作定点核对。

须知偏好使用 `noticeprefs` suite，scenario 为 `unconfirmed`、`outdated`、`confirmed`、`newer`；`failure` 为 Debug 下模拟保存失败的 UI 检查。它只修改 onboarding 中的 `startup_notice_revision`，不清除相机引导记录。`startupui` 会移除这一确认键以检查首次阅读与保存；确认后的冷启动、覆盖安装、熄屏与初始化内部返回另用外部 UI 检查。

### 钱包、审核与 PIN

| suite | 覆盖 |
| --- | --- |
| `walletdetailui` | 工作台与详情：地址二维码、分页、导出切换、钱包列表行高、左滑改名或移除确认、首页视图切换、居中顶栏和抽屉返回；找零切换、导出折叠行和格式按钮在按下期间比对局部像素 |
| `review`、`cardaccountselection`、`signing` | 公开金额与找零向量、输出索引、地址抽屉、拒签提示、卡型 PIN 长度与退格；PIN／PUK 同一次输入期间键位保持固定，清空和退格不改变键位，新输入步骤重新排列；`-e capture_ui true` 加跑进度、放弃确认与二维码布局夹具；未授予相机权限的专用安装可加 `-e scan_permissions true` 检查永久拒权后的设置跳转与重扫 |
| `cardinitpin` | `start_case=0` 检查脚本卡首次设置 PIN 时的两次输入、设置确认页、退出确认抽屉和系统返回取消；`start_case=1` 检查已有 PIN 时的单次输入、验证确认页和贴卡提示 |
| `focused160`（`-e scenario words｜review｜card`） | `words`：内置键盘导入 12/24 词切换、校验失败后单格修改，以及新建 24 词 `REENTER` 原地修改与「继续」提交；`review`：滚动门禁、轻点无效、短滑回弹与完整滑动授权；`card`：无需贴卡的 PIN 管理识别准备页 |

部分验签后的清 PIN 续签、门禁失守和在途迟到回调由 JVM 与 Satochip 模拟卡验证。卡片工具合同的 JVM 定向回归为 `cardInitChecks`、`cardResetChecks`、`cardPinManageChecks`、`keycardManageChecks`、`keycardRegistryChecks`、`cardIdentityChecks` 与 `cardCopyChecks`。这些入口不验证真实系统认证、硬件 Keystore 或 Release 定点。

**档案持久化**（硬件 Keystore）：在空白的专用 Debug 测试安装上按下列顺序传入 `phase` 参数，每次调用均使用新的应用进程：

```sh
adb shell am instrument -w -e suite walletpersistenceu3 -e phase <阶段> "$RUNNER"
```

1. `save`：由公开建档交接夹具进入命名页，经界面保存待配置多签，记录返回的档案 ID 和色槽。
2. `complete` 与 `verify`：额外传入 `-e profile_id <ID> -e color_slot <色槽>`。`complete` 从同一档案进入扫码，出示 `test-vectors/psbt/multisig-core.json` 中账户 0 的原生 P2WSH `policy` 文本二维码，滚动核对后确认；`verify` 冷启动核对描述符、ID 和色槽，并打开只读多签配置。
3. `sort` 与 `verify-sort`：添加第二个同网络公开档案，执行叠卡和列表的定点拖动，再冷启动核对顺序和视图偏好。两个测试档案保留在该测试安装内。

### 档案存储与系统认证

**已通过的实测**。负责人手动添加两个测试钱包，改名并调整顺序，重启应用后核对名称和顺序均保留。Seeker 上首页无钱包行的冷启动、取消认证和熄屏重锁已有设备记录。负责人另行手动确认已有钱包时系统认证、同一前台会话管理免重复认证、取消认证拒绝访问、熄屏解锁后再次认证均通过。下面的隔离档案测试是独立的存储证据，不能用它判断实际列表是否为空。

**档案保留与重建已通过**。负责人确认此前多次覆盖安装后档案仍在，并已手动验证损坏后通过应用界面成功重建和重新建档。覆盖安装不等同于卸载后恢复。钱包档案仅支持 V2 封装。

**V2 格式回归**。`walletProfileRegistryChecks` 保留由 `194dc4f` 的钱包封装代码用公开测试密钥生成的两份固定样本。新实现已通过未开启密码保护及已开启密码保护两种 V2 样本的解密检查。另用 12 组公开测试数据核对改动前后的封装互读。该结果验证格式兼容性，未读取用户手机上的档案。

**隔离模拟器的限制**。API 37 上 `profileStorage` 报告软件密钥，`walletpersistenceu3 save` 未等到档案写入。另一空白安装使用损坏的测试档案，启动显示读取失败，选择清空后要求二次确认，确认后仍返回错误页。此环境仅验证报错及确认界面。不要在有用户数据的安装上制造损坏。

**应用锁与手机锁**。在专用离线设备上通过系统认证开启应用的「密码保护」。冷启动后取消认证，核对仍停留在锁定页，无法进入钱包和卡片工具。重新认证进入首页后熄屏，确认系统锁定。解锁手机后核对应用再次要求认证，通过后才能访问原资料。分别记录首页无钱包行和已有钱包时的结果。首页无钱包行不能证明卡片列表为空。

**隔离存储检查**。以下三个套件仅用于匹配的 Debug 产品和测试 APK。先在无需启动 Activity 的独立临时目录运行：

```sh
adb -d shell am instrument -w -e suite profileStorage "$RUNNER"
```

`profileStorage` 用临时 Android Keystore 密钥和模拟认证检查排序、开启密码保护后重新打开、认证标签及密文损坏、未知版本、保护模式标志篡改、拒绝时保留原文件、重建和重新写入。核对结果中的 AES、HMAC 硬件级别及清理断言。不得把产品固定密钥用于破坏性测试，仅更换文件目录不足以隔离密钥。

**真实认证与跨进程读回**。先确认应用密码保护已开启，设备持有人可连续配合认证。默认使用 `isolatedAuth`。它在应用正常解锁后借助独立测试适配器、目录和认证密钥调用产品的档案注册表、文件存储与封装逻辑，只核对产品包装密钥的属性，不向应用列表写入测试钱包或卡片。

```sh
adb -d shell am instrument -w -e suite isolatedAuth -e phase create "$RUNNER"
# 将本次 create 返回的 fixture_id 填入下行。
PROFILE_ID='<fixture_id>'
adb -d shell am instrument -w -e suite isolatedAuth -e phase rename -e profile_id "$PROFILE_ID" "$RUNNER"
adb -d shell am instrument -w -e suite isolatedAuth -e phase verify -e profile_id "$PROFILE_ID" "$RUNNER"
```

每次调用使用新进程，按顺序逐条执行并在手机上完成系统认证。核对每次的 `result=PASS`、`INSTRUMENTATION_CODE: -1` 和同一个 `fixture_id`。改名后核对密文发生变化，最后检查改名结果、账户、绑定、色槽和标识，确认临时目录与密钥已清理。中途失败先核对残留状态，不盲目重复创建。

**写入应用列表的测试**。仅在获准保存公开夹具、钱包和卡片列表均为空的专用测试安装上，将上述三条命令中的套件名换为 `authfixture160`，使用该套件自己返回的标识。它会保存 `160-UI-TEST-Signet` 和关联模拟卡记录，改名后保留 `160-UI-TEST-Renamed` 与卡片记录。任一列表非空时，创建操作应在写入前拒绝，不清空原有数据。另用正常界面核对列表显示、前台管理不重复认证和有数据时的重锁。排序与多签配置见上方 `walletpersistenceu3` 的独立前置条件。

### 生命周期与跨进程返回

负责人真机确认签名期间开启 Wi-Fi 后会话终止，恢复离线后无法继续原交易。

API 37 Debug 和内部 Release Test 均已通过 `--phase 3` 的 `sign-cancel`、`sign-background`、`sign-recreate`、`kill` 和 `offline-loss`。最后一项仅允许通过 `OMS_ADB_SERIAL` 明确指定的一次性模拟器。预先开启飞行模式并关闭 Wi-Fi 和蓝牙。脚本在首条签名通过后关闭飞行模式，检查会话自行退出，恢复飞行模式并核对冷启动。不能用强停代替该断言。

API 37 Debug 的 `recents` 已通过扫码、签名 PIN 输入和助记词展示用例（1、6、7），只判定会话行为。Debug 和内部 Release Test 另用 `python3 ci/check-host-process.py camera` 通过 `backup_rejection`，将合成数字帧送入公开扫码解析器，核对错误提示、无障碍树、无交易审核及重扫恢复。该检查从取帧后开始。

生命周期定点使用 `python3 ci/check-product-lifecycle.py --phase <阶段> --operation <事件>`，`OMS_ADB_SERIAL` 选择设备（需要已安装匹配产品与测试 APK 的授权设备，会操作前台/后台状态并在用例结束停止应用）。普通失焦按 [02 第 4.5 节](../../02-威胁模型与安全边界.md#45-失焦熄屏与会话终结)判定：B/C 须证实原 `:session` PID 和对应安全状态保留，再主动结束并验证冷启动。Activity 重建会销毁原会话 Activity，测试验证其进程退出。显式结束与强停另行验证。

- 按 `--phase` 选择入口。0、5、7 从卡片初始化进入，1–4 从公开钱包档案进入，6 从签名 PIN 页验证退后台清空输入并回到原交易。`--phase 0 --operation card-pending` 验证 PIN 已提交、等待贴卡时重建 Activity；`--phase 7 --operation screen-off` 验证助记词展示时熄屏退出旧进程。空首页入口由主进程检查。
- 签名中取消、退后台与强停使用和脚本卡导出相同的 0.16 模拟卡，须先准备对应 classpath。退后台前须已验签第一条输入签名，退后台后由 App 关闭贴卡连接并保留这条签名。
- 相机权限用例在「扫描交易」页检查拒权、打开系统设置、授权后返回重扫，再在独立开卡会话验证输入助记词时拒绝外跳并清理。按设备和事件分别记录物理熄屏与相机资源检查结果。
- Binder 的公开核对信息与一次性交接用 `handoffbinder` 套件检查。

跨进程返回不得用驻留在被测进程中的 instrumentation 判断，因为 Android 会在测试进程退出后停止同包其他进程。使用以下入口，均操作公开 UI，不发送真卡命令：

- `python3 ci/check-initialization-return.py`：初始化中止后 `:session` PID 退出、主进程保留、退回「卡片工具」、再次进入「初始化卡片」并退出，最终返回首页「我的钱包」。
- `python3 ci/check-session-handoff.py --serial <设备序列号>`：从生产入口检查初始化识别页和重置识别页普通切出后保留旧进程、显式退出后回到主进程；设备须有可用 NFC。Debug 构建可加 `--kill-session` 检查会话进程异常退出。

## 5. 界面语言

从仓库根目录运行以下检查；全量入口也会执行资源检查、正反例及 `languageChecks`。

```sh
python3 ci/check-localization.py
python3 ci/test-localization.py
python3 ci/test-android-test-language.py
"$OMS_GRADLE" -p app-android --offline --console=plain languageChecks lifecycleChecks accountChecks walletProfileRegistryChecks sessionChecks cardCopyChecks reviewChecks processDebugResources compileDebugAndroidTestKotlin
```

- 资源检查比对默认英文与已注册语言的键、类型、格式参数及复数 `other`，并扫描硬编码。静态匹配只覆盖常用可见调用，间接传递的消息、引擎原因与动态拼接须逐处人工复核。第三语言只用临时测试资源检验，不进入产品包。
- `languageChecks` 校验首选解析、显式保存与重读、系统设置替身、公开消息与复数参数。钱包档案检查用另一语言重开同一份公开单签和多签夹具，比对档案、地址、账户导出文本及两种 CBOR 载荷。

### 设备语言矩阵

- **前置**：先按[统一入口](../测试与验收.md#1-提交前的统一入口)跑全量；分别使用 API 26–32 和 33+ 的隔离模拟器。夹具会确认测试安装的用前须知。
- **命令**：按[语言矩阵](../Android界面本地化.md#1-语言选择与系统回退契约)设置系统首选、次选及应用偏好后运行；预期简中时把 `en` 换成 `zh-Hans`。

  ```sh
  adb shell am instrument -w -e suite language -e expected en "$RUNNER"
  ```

- **核对**：主进程与新建会话实际读取的标题、测试 APK 专有法语资源的语言选择与缺项英文回退；系统第一项为 `es`、第二项为 `zh-CN` 时的英文标题；设置中选中项、双向手选、点当前项、冷启动和 33+ 系统外部设置与清除。用公开夹具触发配置重建，按 [02](../../02-威胁模型与安全边界.md) 检查 A/B/C 级处理与窗口保护。不采集秘密明文。
- **签名中断后的配置重建**：先准备 [Satochip 0.16 模拟卡](硬件卡验收.md#完整模拟器与同卡对照)，运行 `python3 ci/check-product-lifecycle.py --phase 3 --operation sign-recreate`，确认进度保留、PIN 和授权清除、旧会话退出、冷启动状态为空。

### 页面语言走查

内部 Release Test 可在不截图的情况下核对设置、帮助、安全说明和许可页。安装同次构建的产品包与测试包，设 `LANG_TAG=en` 或 `zh-Hans` 后运行：

```sh
adb shell am instrument -w -e suite settings -e language "$LANG_TAG" "$RUNNER"
adb shell am instrument -w -e suite cardlanguage -e language "$LANG_TAG" "$RUNNER"
```

以上入口不传 `capture_ui`。设置页交互断言不覆盖实际截图效果。若仅内部 Release Test 出现缺类、缺方法或缺字段，先核对配套 APK 和 `app-android/proguard-release-test.pro` 中独立测试包调用的接口。保留完整失败栈，复验时同时检查语言恢复。

在隔离的 Debug 测试安装上分别设 `LANG_TAG=en` 和 `LANG_TAG=zh-Hans` 运行以下命令。普通套件省略 `-e language` 时默认英文。`cardlanguage` 省略该参数时沿用当前应用语言。`settings` 先检查跟随系统以及两种语言的双向切换，再按指定语言检查页面。`language` 只核对已有语言与预期是否相符，保留独立的中英文标题样例。

每轮从未确认须知、无真实钱包的离线环境开始，在常规宽度和 360 dp 窄屏、字体倍率 1.3 下检查。设备布局须结合实际画面验收。

```sh
adb shell am instrument -w -e suite startupui -e language "$LANG_TAG" "$RUNNER"
adb shell am instrument -w -e suite settings -e capture_ui true -e language "$LANG_TAG" "$RUNNER"
adb shell am instrument -w -e suite walletdetailui -e language "$LANG_TAG" "$RUNNER"
```

1. 须知读到底才能确认；打开安全说明、返回、确认后进入空钱包首页，检查添加按钮及卡片工具描述。
2. 设置页检查语言自称、安全说明、使用指南、关于、证书指纹和许可；长文可滚动，返回按钮不遮挡标题。
3. 钱包列表、详情、地址、账户导出和管理中，长地址、路径、指纹可完整阅读，按钮可操作；另核对地址匹配、未找到、跨网络、保存与临时使用提示。

卡片文案（不点击重置、不接触真卡、不截图或录屏，不代替开卡、凭据管理或重置的真卡验收）：

```sh
"$OMS_GRADLE" -p app-android --offline --console=plain processDebugResources cardCopyChecks cardErrorChecks cardInitChecks cardPinManageChecks cardResetChecks keycardManageChecks keycardRegistryChecks cardIdentityChecks pinChecks inputChecks compileDebugAndroidTestKotlin
adb shell am instrument -w -e suite cardlanguage -e language "$LANG_TAG" "$RUNNER"
```

按上面的双语、窄屏和放大字体组合运行，在确认页展开「查看卡片身份信息」核对 Satochip 0.12 身份公钥与信任说明、恢复时的合成指纹核对、新 PIN 写入中断和 Keycard 重置确认：警告可滚动读完、指纹完整、操作可达；勾选备份确认前及取消勾选后，重置按钮均禁用。

扫码与交易（截图仅用于公开夹具）：

```sh
"$OMS_GRADLE" -p app-android --offline --console=plain processDebugResources cameraChecks qrChecks reviewChecks signingChecks accountChecks sessionChecks compileDebugAndroidTestKotlin
adb shell am instrument -w -e suite review -e capture_ui true -e language "$LANG_TAG" "$RUNNER"
adb shell am instrument -w -e suite signing -e start_case 0 -e capture_ui true -e language "$LANG_TAG" "$RUNNER"
adb shell am instrument -w -e suite signing -e start_case 1 -e capture_ui true -e language "$LANG_TAG" "$RUNNER"
```

- 审核页的付款、已验证找零、手续费警告、时间锁、地址末位、拒签原因和长英文警告须能完整读到；滑块门禁在双语下行为一致。
- 签名进度、中断和导出页核对放弃确认、取消、返回、二维码密度与速度、剩余签名数、同卡续签提示和按钮可达。扫码权限另在未授权的隔离安装加 `-e scan_permissions true` 核对。

## 6. 页面截图保护

**人工验收已通过**。负责人确认 Android 窗口保护测试成功，当前窗口保护待验项已完成。具体逐页和悬浮窗操作未另行记录，以下模拟器采样保留其原有证据边界。

负责人在手机上确认敏感页面截屏与最近任务预览均未泄露敏感内容，分屏防护通过。未分别记录分屏被拒或会话终止的具体路径，也未逐页逐帧核对。

API 37 内部 Release Test 实测使用硬件加速窗口。通过系统窗口状态核对主入口与独立会话均有 `HIDE_NON_SYSTEM_OVERLAY_WINDOWS`。`cardinit 0`、`cardinit 1`、`keycardcredentials` 和 `singlesig 0` 四个套件通过，覆盖开卡生成、导入、凭据和交易页的窗口标志断言。

系统截屏抽查中普通页面有可见内容。初次抽查只在截屏前读取标志，导入和凭据流程各有一次读到保护标志但截屏非黑。复测在截屏前后核对同一窗口，仅统计两次均有 `FLAG_SECURE` 的样本，导入 122 帧、凭据 2 帧的内容区全部为黑色。切换期间标志有变化的帧未判定。窗口标志和抽样结果不能证明逐页遮蔽、实际悬浮窗隐藏或最近任务缩略图安全。请求自由窗口时系统仍报告 `nonResizable` 和 `fullscreen`，该模拟器未覆盖多窗口。

悬浮窗防护定点检查在 Android 12 及以上分别核对主入口和独立会话窗口，确认系统窗口状态已启用隐藏非系统悬浮窗。使用专用测试设备及受控非系统悬浮窗时，核对进入应用后隐藏、离开后恢复，并检查系统认证、相机授权和审核操作。只检查窗口标志时单独记录，不能据此声称实际遮挡测试通过。Android 8–11 核对应用仍可启动并进入会话。

截图策略以 [02 第 4.6 节](../../02-威胁模型与安全边界.md#46-截图与最近任务预览)为准，按该节逐页核对 Release 窗口。窗口检查按 debuggable 标记验证两种策略；Release 包体检查必须拒绝 debuggable，不增加产品内运行时开关。

- **何时运行**：改动涉及秘密明文页、窗口保护或页面切换时。
- **命令**：Release 定点用 `python3 ci/check-host-process.py` 的 `cardinit 0`、`cardinit 1`、`keycardcredentials` 和 `singlesig 0`，分别覆盖生成、导入、凭据和交易；首页和卡片工具页单跑 `adb shell am instrument -w -e suite host -e mode navigation "$RUNNER"`。用系统截屏验证普通画面可捕获、保护画面被遮蔽，记录系统版本和渲染方式。
- **覆盖**：进入秘密页、从秘密页切回普通页的帧提交边界、Android 8/9 或软件渲染窗口保持保护至关闭的回退，以及普通页面进入最近任务预览。
- **截图约定**：现有套件可附加 `-e capture_ui true`，截图写入测试包的 `externalCacheDir/ui-snapshots`，只用于公开测试向量、合成秘密和空白/公开状态页面，绝不截图真实助记词、密码短语、PUK 或备份。拉取后可删除该缓存。
- **不能证明**：状态夹具和公开备份替身只支持视觉比较，不作为真卡成功或随机生成的验收依据。

## 7. 设备实测记录归档

以下归档从状态文档下沉至此，按设备与构建类型区分人工确认、模拟器测试和自动化证据，判定方法见[验收原则](../../05-开发方法与验收原则.md#1-验收原则)。完整门禁与可重复构建记录见[第 2 节](#2-单签多签与导出裁判)。

### Seeker 定点与生命周期实测（Android 16 / API 36）

- **交易审核与签名导出**。五种单签用例和多签页面均已验证到贴卡确认。手机通过 ADB 连接 Satochip 0.16 模拟卡，7 个签名导出用例及外部核验通过。手机真卡与 Sparrow 的四笔交易及两项异常操作另由负责人实测通过。详见[第 2 节](#2-单签多签与导出裁判)。
- **界面与语言**。Debug 在 360 dp、字体倍率 1.3 下通过中英文首页、设置、钱包详情、卡片提示与错误页定点检查。内部 Release Test 通过英文设置页、中英文卡片提示、导航及部分安全窗口断言。
- **会话与清理**。Debug 按 Home 键后，助记词页（A 级）会话终结，PIN 页（B 级）保留会话并清空已输入的 PIN，审核页（C 级）保留原会话。另验证了助记词页重建、临时钱包主动退出与退后台清理，以及会话结束后的冷启动状态。
- **初始化与错卡**。Debug 与内部 Release Test 均用公开夹具通过助记词回看、输错后重考及展示和重输页面的无障碍检查。脚本卡用例验证了 Satochip 首贴识别 0.12 后拒绝换入 0.16，以及 Keycard 凭据流程拒绝身份不匹配的卡。身份核对结果见[身份核对记录](硬件卡验收.md#手机-nfc-身份核对)。
- **相机与离线提示**。Debug 验证了相机拒权后跳转设置、授权返回重扫、重复开关与失败恢复，10 轮开关的资源采样符合用例上限。离线提示使用公开状态夹具检查，未切换真实网络。
- **物理熄屏**。内部 Release Test 在应用密码保护关闭时通过 7 项熄屏检查。备份输入、密码短语输入和助记词展示页的旧会话退出。扫码、审核和重新授权页恢复原会话。签名 PIN 页保留会话，清空已输入的数字并显示新键盘。逐项结束后冷启动均无会话残留。
- **应用重锁**。在首页没有已保存钱包行时，开启密码保护后冷启动要求系统认证。取消后停留在锁定页，重新认证可进入首页。物理锁屏后解锁手机，应用再次要求认证。Debug 另通过 Android KeyInfo 核对了应用档案包装密钥的 TEE 硬件保护、认证要求和 30 秒有效期。
- **已有钱包时的认证（负责人手动确认）**。系统认证后可访问钱包，同一前台会话内管理钱包无需重复认证。取消认证无法进入钱包，熄屏并解锁手机后应用重新要求认证。

### 隔离档案实测（Seeker，Debug）

- **真实系统认证**。使用独立目录、独立硬件包装密钥和公开 Signet 测试钱包。三个进程分别完成认证后创建、读回并改名、再次读回核对。档案标识、账户、卡片绑定和色槽保持一致，改名后密文发生变化。
- **模拟认证**。使用临时 TEE 支持的 AES 和 HMAC 密钥，通过排序、损坏后重建及重新写入检查。篡改认证标签、密文、版本或保护模式标志均被拒绝。此结果不涵盖合法旧密文回放，限制见 [02 第 3.2 节](../../02-威胁模型与安全边界.md#32-手机上保存的公开钱包档案)。

### 负责人补充的手机人工实测

- **档案保留与重建**。多次覆盖安装后原有钱包档案保留。负责人另确认实际应用在档案损坏后成功重建并重新建档。上述结果不涵盖卸载清除数据或跨设备恢复。
- **换机等效恢复演练**。负责人在 Seeker 上卸载并清除应用数据后重新安装，贴原测试卡重建钱包，确认钱包地址与交易均正常。该演练采用同机清数据重装等效模拟，未覆盖不同型号手机及未单独留存卡型或观察钱包重建操作记录，按负责人确认记为通过。
- **钱包管理**。添加两个测试钱包、改名、调整顺序，重启应用后名称和顺序保留。
- **离线门禁**。签名途中开启 Wi-Fi 会终止会话，恢复离线后不能继续原交易。
- **窗口保护**。敏感页面截屏和最近任务预览均未暴露敏感内容。分屏防护符合预期，未区分系统拒绝分屏与应用终止敏感会话。

### API 37 隔离模拟器实测

- **签名中断**。Debug 和内部 Release Test 配合 Satochip 0.16 模拟卡，在双输入交易第一条签名验签通过后分别取消、切后台、重建界面、强停及关闭飞行模式。取消丢弃交易，后台保留已验证进度并清理授权，离线条件失守时会话进程退出。各例结束后冷启动无残留。
- **最近任务与扫码**。进入最近任务时，助记词展示会话终结，签名 PIN 页清空输入并显示新键盘，扫码页恢复原会话。Debug 和内部 Release Test 注入备份格式的合成数字帧后显示错误，无障碍树未发现测试标记，未进入交易审核，重扫成功。未使用光学实扫。
- **窗口保护**。内部 Release Test 在硬件加速窗口中，开卡生成、导入、凭据和单签的窗口断言通过。普通页面能截屏，导入与凭据流程复测时，截屏前后均启用保护的 124 帧内容区全黑（初测两帧标志与截屏不一致，后续人工验收已由负责人确认通过）。主入口和独立会话均观察到隐藏非系统悬浮窗标志。请求自由窗口后系统仍以全屏启动，未覆盖多窗口。
- **钱包档案**。损坏的测试文件触发读取失败页和清空前二次确认。模拟器密钥检查报告软件密钥，实际保存钱包超时，确认重建后仍在错误页。该模拟器未能验证成功路径，真机人工结果见上文。
