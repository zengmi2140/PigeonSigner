# Pigeon Signer：架构设计

> **读者**：开发者、Agent 与安全审计方；新增 crate、新增依赖、改模块边界前必读。

本文定义模块职责、依赖方向和信任边界。安全条件与风险见 [02](02-threat-model.md)，接口与协议见 [04](04-interfaces.md)，具体源码入口见[代码导航](development/code-navigation.md)。

## 1. 核心与后端

`oms-core` 决定一笔交易能否签、签哪些输入以及如何核验结果。硬件卡后端通过 `oms-signer-api` 执行账户读取与签名。`oms-ffi` 在编译期组装后端，Android 负责交互和平台能力。

下图箭头从使用方指向直接依赖。只画手机产品的内部依赖，不含开发工具、测试依赖和外部库。

```mermaid
flowchart TB
    APP["app-android"] --> FFI["oms-ffi"]
    FFI --> CORE["oms-core"]
    FFI --> INIT["oms-card-provisioning"]
    FFI --> SC["oms-signer-satochip"]
    FFI --> KC["oms-signer-keycard"]
    FFI --> API["oms-signer-api"]
    CORE --> API
    INIT --> API
    SC --> API
    KC --> API
```

- 在工作区内，core、开卡库和两个卡后端各自只依赖 API。API 不依赖其他工作区 crate。卡后端之间不能互相调用，也不能引入开卡库。
- `Signer::sign` 在 Rust 侧为阻塞调用，对 UI 异步并通过监听器逐条返回，可中断、可取消、可续签。新增后端只在新实现和组装层接入。若必须改动 core、API 或已有后端，先停止并报告。
- 平台回调沿运行时调用链返回。Rust 只接收契约定义的类型，不能反向依赖 Android 或桌面适配器。

## 2. 部署与数据流

### 2.1 从交易二维码到已签 PSBT

| 阶段 | 数据流与信任边界 |
| --- | --- |
| 构造与导入 | Sparrow 等观察钱包查询余额、构造 PSBT 并负责广播。专用离线手机只通过二维码与观察钱包交换公开数据。相机帧、二维码载荷和 PSBT 自报的归属均不可信。 |
| 建立钱包 | 本机账户只能从硬件卡读取。可载入已确认的公开档案离线审单。导入多签配置必须匹配本机账户并经用户确认。PSBT 无权建立或修改钱包。 |
| 审核与确认 | core 按当前钱包独立派生，计算输入归属、找零、付款与费用。无法证明为找零的输出按付款展示。无完整描述符的多签只做[受限核验](04-interfaces.md#33-当前钱包)。Android 展示 core 的结论并收集用户确认。 |
| 授权与签名 | 用户确认后，core 在调用后端前锁定签名计划。FFI 协调贴卡与授权，卡族核对身份，core 实时比对完整账户。后端按计划把路径、摘要与算法交给卡，日常私钥运算留在安全元件。 |
| 验签与回传 | core 用预期公钥独立验证每条签名，通过后才计入进度并写回 PSBT。FFI 仅回调已验证进度。手机用二维码回传，最终化与广播留给观察钱包。 |

手机承担可信显示与交易解析。卡片握手只能证明相应的身份私钥持有关系，无法替代钱包归属核对或用户审单。签名与续签规则见 [02 第 2 节](02-threat-model.md#2-交易钱包与授权安全)。

### 2.2 开卡与恢复写卡

1. FFI 按卡型组织设置和身份锁定。生成新助记词时，FFI 将 Satochip 的 `CardRandom` 或 Keycard 的挑战响应转换为开卡库的 `ExternalEntropy`，通过一次性句柄移交，仅在开卡库内混合手机与卡片熵。导入备份时跳过取熵。
2. 开卡库在会话内校验备份，派生写卡种子与预期公开账户。FFI 的秘密输入对象处理密码短语的逐标量输入、显示和修订确认，壳层只持不透明句柄和短暂的可清零数据。
3. FFI 把写卡材料交给目标卡后端。后端负责协议、同卡核对与读回，写入结果须对照独立派生的公开数据。读回一致不能证明卡片来源可信。秘密清理和取熵失败策略见 [02 第 4 节](02-threat-model.md#4-秘密处理与生命周期)。

## 3. 平台与开发工具

### 3.1 Android 进程与平台适配

| 边界 | 职责 |
| --- | --- |
| 主进程 | 首页、网络选择、已保存钱包详情、公开钱包档案与卡片记录。主进程管理硬件 Keystore 密钥和解锁状态，Rust 校验身份公钥有效性，校验失败须报错。 |
| `:session` 进程 | 秘密输入、临时钱包、交易扫码与签名、NFC 授权、卡片初始化和重置。控制器管理生命周期、门禁和页面状态，Compose 渲染并转交用户操作。 |
| 进程交接 | 通过同 UID Binder 传递受限公开配置、已核验公开档案、卡片记录请求、导航和清理结果。交易、PIN、词序号与私钥材料不跨进程。需要继续核对时须等待旧进程退出。 |
| 平台接口 | core 定义 `QrScanner`、`QrCodec` 和解析预算，API 定义 `CardChannel`。FFI 桥接编解码与卡通道，Android 把公开扫码帧交给 `QrSession`，通过 `IsoDep` 传输卡片字节。 |

产品 Rust 不联网、不访问文件系统、不打印。Android 相机只接收公开交易、地址与多签配置，禁止扫描种子二维码。档案保护和失焦处理分别见 [02 第 3.2 节](02-threat-model.md#32-手机上保存的公开钱包档案)与[第 4 节](02-threat-model.md#4-秘密处理与生命周期)。

### 3.2 桌面与测试隔离

- `oms-cli` 可读写桌面 PSBT 文件，导出描述符和地址，供 Sparrow 与 Bitcoin Core 比对。`card-init` 调用 `oms-ffi` 复用 Android 初始化会话，禁止反向依赖。
- `oms-pcsc` 仅实现 `CardChannel`，通过 PC/SC 连接 USB 读卡器。重连前释放旧独占通道。卡后端无需区分 PC/SC 与 NFC。
- `oms-signer-seed-testing` 提供软件签名测试实现，工作区内只依赖 API 和开卡库。除 `oms-cli` 外只允许作为开发依赖（`dev-dependency`）。上述三个 crate 均不得进入手机发布依赖图。
- 桌面可用固定向量和替身验证交易逻辑。PC/SC 真卡、Android、NFC 与光学互通分别按[测试与验收](development/testing.md)取证。

## 4. 模块分层

| 产品模块 | 负责 | 边界 |
| --- | --- | --- |
| `app-android` | 权限、界面、进程、受保护存储、相机与 NFC | 不计算交易安全结论，不自行判断同卡或维护卡型规则。 |
| `oms-ffi` | UniFFI 绑定、后端工厂、会话与授权句柄、平台回调和卡片管理流程 | 协调操作，不另设交易策略或实现密码学。 |
| `oms-core` | PSBT v0、描述符、地址与找零核验、审核数据、签名哈希与计划、验签、写回、二维码识别与分帧状态 | 只通过 API 使用后端，不持有私钥，不感知种子、卡、NFC、PIN 或 APDU。 |
| `oms-signer-api` | `Signer`、能力声明、计划、结果、错误与 `CardChannel` | 使用自定义类型及字节数据，不暴露 `bitcoin` 或平台类型。 |
| `oms-card-provisioning` | 开卡助记词、混熵、备份校验、密码短语、种子和预期账户派生 | 秘密运算使用专用线程并在运算后覆盖栈。不实现 `Signer`，不提供通用种子导出。 |
| `oms-signer-satochip` | 双版本识别、安全通道、APDU 与状态字、授权、账户派生、签名、开卡、改密及重置 | 卡片管理状态机独立于签名契约，版本差异留在后端。 |
| `oms-signer-keycard` | 身份与证书、v2 通道、PIN／PUK、钱包读写、ECDSA 与 BIP86 Schnorr、重置 | 识别、授权和管理分开，读到证书不自动授信。 |

### 4.1 oms-ffi 的卡族分派

各操作在 Android、FFI 与两个后端的源码入口见[硬件卡代码导航](development/code-navigation.md#3-硬件卡与秘密处理)。签名层通过 `Signer` 扩展。编入产品的卡族需逐一审批，集合封闭，因此组装层用枚举与穷尽 `match`，让编译器检查新增卡族时遗漏的分派点。

- **通用会话**。保存代次、修订号、授权和钱包会话。首次授权返回的 `CardIdentity` 对通用层不透明，后续原样交给 `authorize_locked`。通用层不解释身份、不比较公钥、不决定信任、不转换卡片错误。
- **卡族适配**。负责身份重建、握手与 PIN 顺序、卡型转换、凭据格式、保留条件和错误映射。`SessionPin` 只提供一次性可清零副本。未登记临时卡不跨贴保留 PIN。所有卡族都先锁定身份再发送 PIN（[02 第 5 节](02-threat-model.md#5-satochip-安全边界)）。
- **壳应用**。经 `card_model_info` 获取 PIN 长度和可选账户类型。锁定公钥只供展示。用户选择账户类型后仍按后端实际能力检查。通道桥仅传输字节，不能承担卡族决策。
- **管理操作**。初始化、改 PIN、PUK 解锁和重置由 FFI 按能力协调，卡后端执行协议。一次性授权、取消、结果未知与只读核对独立于 `Signer`。Android 只保存规范允许的公开待核查信息。详见[卡片公共接口](protocols/card-interface.md)。

### 4.2 oms-signer-keycard 的识别与授权约束

- **只读识别不能放行**：识别阶段不发 PIN、不建安全通道、不写卡，仅用于拒绝或签发者分类；证书只证明 CA 签名，不等于私钥持有证明。产品端不编入生产 CA 自动授权锚（[02 第 6.1 节](02-threat-model.md#61-身份验证与签名授权)）。管理入口须与 IdentApplet 交叉核对，不一致即中止。
- **授权顺序是架构硬约束**：SELECT 识别 → 签发者判定 → v2 握手 → 6 位 PIN。身份未通过前不产生 PIN 字节；任一失败即关通道，重试必须重新识别与握手。
- **只读公开账户与独立验签**：绝不请求私钥或主链码；后端核对计划公钥并本地验签，core 仍按计划独立验签。具体 APDU 字节、TLV 容错、状态位、错误映射与 BIP86 Schnorr 命令见 [Keycard 协议](protocols/keycard.md)，向量与来源见 [`test-vectors/keycard/`](../../test-vectors/keycard/README.md)。

## 5. 架构不变量

1. **唯一交易策略**。所有账户脚本、归属、找零、摘要、签名计划和签名校验由 core 统一处理。后端只能增加拒绝条件，壳应用不能放行。新增单签地址类型沿用这一分工，API 传递明确的算法和签名请求，含 BIP86 请求。见 [04 第 3.4 节](04-interfaces.md#34-单签账户类型)。
2. **会话绑定**。core 持有与后端无关的交易会话，绑定本机账户、网络、完整审核数据及适用的钱包策略。FFI 持有操作句柄与授权。切换账户时递增修订号，撤销旧请求。
3. **进度与恢复**。已审核交易、锁定计划和已验签结果在内存中不可变。续签重读账户、逐输入核对预期公钥，只补签未完成项。审核页返回仅放弃当前交易，签名中取消则结束会话。取消后的迟到回调全部丢弃。秘密会话与临时钱包不跨重启。
4. **秘密所有权**。秘密由 Rust 会话持有，无全局种子单例。自有秘密类型全部使用 `Zeroizing`。壳层只短暂经手整数与可清零字节数组，传入后立即填零。上游与编译器副本按 02 分层处理。
5. **可替换的平台能力**。交易逻辑可脱离 Android 在桌面验证。平台只注入约定能力，后端由 FFI 组装。更换设备通道、界面或卡族不得改写交易安全规则。

## 6. 技术栈与依赖白名单

| 层次 | 技术与选型 |
| --- | --- |
| 逻辑与构建 | Cargo 工作区，Rust stable 版本由 `rust-toolchain.toml` 固定。Android 用 Gradle、Kotlin、cargo-ndk 编译并打包各 ABI 原生库。 |
| Bitcoin | rust-bitcoin 处理 PSBT、BIP32、签名哈希和地址。miniscript 处理描述符与多路径派生，bip39 处理助记词，secp256k1 提供曲线运算和验签。 |
| ECDSA 签名 | `oms-signer-seed-testing` 使用 secp256k1 库的 RFC 6979 确定性 nonce。Satochip 在卡内生成 nonce，按 [05 第 3 节](05-development-principles.md#3-外部裁判每一条安全性结论都由项目外的工具裁定)独立验证签名有效性，不要求 DER 字节一致。 |
| 秘密与错误 | zeroize 擦除自有缓冲，FFI 使用 zeroizing-alloc 在释放时擦除 Rust 堆分配。thiserror 定义错误类型。 |
| 卡片通道 | Satochip 使用 RustCrypto AES-CBC、HMAC 和 SHA。Keycard v2 使用 HKDF-SHA256、AES-128-CCM 与 secp256k1 公钥恢复。随机源隔离见[第 6.1 节](#61-rust-直接依赖白名单)，来源审批见 [05 第 6 节](05-development-principles.md#6-卡片来源审批与独立验证)。 |
| 平台接入 | UniFFI 生成 Kotlin/JNA 绑定。Jetpack Compose 渲染，CameraX 与 zxing-cpp 扫码，Hummingbird 处理 UR，BBQr 使用系统 Inflater 解压。 |

### 6.1 Rust 直接依赖白名单

[依赖护栏](../../ci/check-deps.py)检查直接依赖和方向，[`deny.toml`](../../deny.toml)约束来源、许可与安全公告。任何新增或调整均按 [05 第 2.1 节](05-development-principles.md#21-依赖与测试向量的来源审批)审批。

| crate | 允许出现在 | 用途 |
| --- | --- | --- |
| `bitcoin` | `oms-core`、`oms-card-provisioning`、`oms-signer-satochip`、`oms-signer-seed-testing`、`oms-cli`、`oms-signer-keycard` | Bitcoin 协议；Keycard 使用 `hashes` 的 HASH160 指纹、`bip32` 的 xpub 输出及 BIP86 `TapTweak` 计算（`TapTweak` / `TapTweakHash`） |
| `miniscript`、`bip39` | `oms-core`、`oms-card-provisioning`、`oms-signer-satochip`、`oms-signer-seed-testing`、`oms-cli` | Bitcoin 协议 |
| `secp256k1` | 同上，另加 `oms-signer-keycard` | 曲线运算；Satochip 0.12 使用 `recovery` 恢复首贴握手的候选身份公钥；Keycard 使用 `recovery` 恢复证书 CA 公钥，并用曲线库验证握手签名和计算 ECDH |
| `zeroize` | 所有 crate | 秘密擦除 |
| `thiserror` | 所有 crate | 错误类型 |
| `uniffi` | 仅 `oms-ffi` | FFI |
| `zeroizing-alloc` | 仅 `oms-ffi` | 释放时清零的全局分配器；开启 `reference_impl` 特性，版本不低于 0.1.1 |
| `aes`、`sha2` | `oms-signer-satochip`、`oms-signer-keycard` | 安全通道密钥与哈希原语 |
| `cbc`、`hmac`、`sha1` | 仅 `oms-signer-satochip` | 安全通道 |
| `hkdf`、`ccm` | 仅 `oms-signer-keycard` | Secure Channel v2 的 HKDF-SHA256 会话密钥派生与 AES-128-CCM 信封；`ccm` 用 `default-features = false`，只作 AEAD 原语 |
| `getrandom` | `oms-signer-satochip`；`oms-card-provisioning` 仅 `src/entropy.rs`；`oms-signer-keycard` 仅 `src/random.rs` | 卡片随机值、BIP39 熵、握手临时密钥与 HKDF 盐、Keycard 自刷身份、一次性签发密钥及 PUK |
| `pcsc` | 仅 `oms-pcsc` | 桌面读卡器 |
| `clap` | 仅 `oms-cli` | 命令行参数 |
| `hex` | 测试与 `oms-cli` | 测试向量读写 |
| `serde_json` | 仅 dev-dependency | 读取 JSON 测试向量；只用 `serde_json::Value`，不引入 serde derive。版本不低于 1.0.157，以包含 RustSec 公告 2026-0649、2026-0650 和 2026-0659 的修复 |

随机源隔离要求：产品 Rust 只允许上表所列入口使用 `getrandom`；Keycard 的握手临时密钥、HKDF 盐、自刷身份、一次性签发密钥与 PUK 只走 `oms-signer-keycard/src/random.rs`，禁止同 crate 其他模块或测试直接取随机数或使用 `rand`。开卡混熵与 `ExternalEntropy` 构造限制见[卡片公共接口](protocols/card-interface.md#32-熵混合与生成入口)。

不在表中的 crate 一律不得引入，包括 `tokio`、`serde`（JSON 测试向量只用表中的 `serde_json` dev-dependency）、`rand`、`log`、`anyhow`。

许可证只允许 MIT / Apache-2.0 / BSD / CC0 / MPL-2.0 / Unicode；来源只允许 crates.io。唯一例外：`bitcoin` 的传递依赖 `hex_lit`（编译期十六进制字面量宏，无依赖）使用 MITNFA（MIT 加"修改版不得冒用原作者名义"），`deny.toml` 只对这一个 crate 放行，不进入全局白名单。

本项目自身以 MIT / Apache-2.0 双许可证发布，工作区 `Cargo.toml` 写 `license = "MIT OR Apache-2.0"`；Android 依赖按同一许可证清单审核。

### 6.2 选型依据

- Rust 让 Android 与未来 iOS 复用同一份核心；miniscript 提供描述符及 BIP67 多签派生，zeroize 可擦除自有缓冲区。代价是双语言与 FFI 构建管线，上游及编译器副本边界见 02。平台原生 UI 直接接入相机、NFC、权限与安全窗口。
- Hummingbird 与 Sparrow 使用同一 UR 实现；BBQr 由壳应用按规范处理固定头部分片并使用系统解压库，均由固定外部样例验证。zxing-cpp 用于高帧率公开二维码，不引入 Google Play Services；相机永不扫描种子二维码。
- UniFFI 提供 Kotlin 与未来 Swift 绑定；bdk-ffi 仅作为构建工程参照，不引入链同步和持久化所需的 BDK 钱包组件。iOS 尚无工程，平台与工具选型需启动时核实。
- Satochip 协议层用 Rust 在平台间复用，每个响应由后端检查；命令、固定来源及安全通道限制见 [Satochip 协议](protocols/satochip.md)。

## 7. 实际依赖与参照关系

运行依赖及允许用途由第 6 节维护，版本与特性以已审批的 Cargo/Gradle 清单及锁文件为准，不在这里重复一份依赖表。

### 7.1 外部工具与规范

Sparrow 是观察钱包与互通目标；Bitcoin Core、离线 Ian Coleman 和匹配版本的 pysatochip 提供独立裁判，来源与固定版本见 ci/toolchain.json、test-vectors/ 下的来源清单及 05。Satochip Applet 只提供协议事实与模拟验证，模拟卡不能替代真实 NFC。Keycard Applet 4.0 / 4.0.1 与官方 keycard-go、keycard-cli 提供 Keycard 协议事实与只读探针的裁判，固定版本、文件摘要与生产／测试 CA 锚见 `test-vectors/keycard/sources.json`。

### 7.2 行为与测试参照

SeedSigner / ShieldSigner 提供交易审核流程、二维码行为与公开测试夹具，本项目按规范重新实现，不移植其 Python、embit 或树莓派平台层。已批准的行为差异在 04 和对应向量中维护，不承诺所有异常输入与参照完全相同。

PSBT 与二维码基准的固定 commit、源文件摘要见 [PSBT 向量说明](../../test-vectors/psbt/README.md)与[二维码来源](../../test-vectors/qr/README.md)；卡协议事实、Applet 与 pysatochip 的固定版本见 test-vectors/satochip/sources.json。Satochip-Java、Swift 等只按 04 指定用途参照，不能替代固定协议来源。

### 7.3 复用原则

1. **直接复用跨平台 Rust 库**，不重复实现 Bitcoin 底层密码学。
2. **移植 SeedSigner 的安全规则与签名流程**，而非逐行翻译 Python。
3. **优先复用测试用例**：让 Rust 实现与基准版本对相同 PSBT 得出一致的验收结论。
4. **严格区分可信与不可信数据**：后端提供的可信账户公开信息用于独立验证 PSBT 自报路径、输入和找零。
5. **处理许可证**：SeedSigner、ShieldSigner（MIT）与 Satochip-Java（Apache-2.0）的代码可以搬运，在 `THIRD_PARTY_NOTICES.md` 保留版权声明；SatochipApplet（AGPL-3.0）、pysatochip（LGPL-3.0）、Satochip-Utils（GPL-3.0）与未声明许可证的 SatochipSwift 只阅读或作为工具运行，不搬运、不逐行翻译代码。Keycard Applet（Apache-2.0）与 keycard-go、keycard-cli（MPL-2.0）按同样方式只阅读或作为工具运行，不搬运、不逐行翻译代码。
