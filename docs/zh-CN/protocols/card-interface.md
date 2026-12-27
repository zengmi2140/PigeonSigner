# Pigeon Signer：卡片公共接口

> **读者**：实现和审查跨卡族 FFI 会话、卡型规则、本机卡片身份记录、开卡助记词／混熵、凭据管理与写卡中断核对的开发者、Agent 与审计方。

本文规定 Satochip 与 Keycard 共用的卡片模型、身份记录、开卡材料与凭据管理契约。各卡族的命令、安全通道、版本差异与错误映射分别见 [Satochip 协议](satochip.md)和 [Keycard 协议](keycard.md)；签名计划与交易核验见 [04 接口与规范](../04-interfaces.md)；安全边界与秘密生命周期见 [02](../02-threat-model.md)。

## 1. 卡片模型与卡型规则

首次建档由用户在贴卡前选择卡族，首贴确认具体型号。PIN 规则与刷卡前可选账户类型都由 Rust 按卡型给出，壳应用只读这些事实，不自行维护规则；分层理由见 [03 第 4.1 节](../03-architecture.md#41-oms-ffi-的卡族分派)。以下类型与方法由 `oms-ffi` 经 UniFFI 导出。

| 接口 | 语义 |
| --- | --- |
| `CardModel` | 壳应用自动识别定档（或识别失败后手动兜底选择）并锁定的卡型，也是唯一的 FFI 卡型类型：`SatochipV0_12`、`SatochipV0_16`、`Keycard4`。 |
| `CardFamily` / `CrossFamilyCardProbe::probe_selected_family` | 首次建档用 `Satochip` 或 `Keycard` 限定探测。只发送所选卡族的命令，沿用同族版本、钱包状态和零 PIN 身份检查。返回前关闭通道。 |
| `CardReadiness` | 跨卡族单贴探测返回的卡片就绪状态：`Ready`（已有钱包可签名）或 `Uninitialized`（空白／未初始化，用于直通引导初始化）。 |
| `CardManagementIdentification` / `identify_card_for_management(channel)` | 跨卡族管理只读识别（供「初始化新卡」「重置卡片」）：同一 NFC 连接内先尝试 Satochip SELECT（0.12 再发 GET STATUS），返回 `AppletUnavailable` 时再尝试 Keycard 4.0 SELECT + IdentApplet；零 PIN、不开安全通道、不写卡，返回前关闭通道。 |
| `CrossFamilyCardProbe`（`probe_for_signing` / `verify_other_card`） | 跨卡族单贴零 PIN 签名／核验探测句柄：同一连接内先试 Satochip（判空白或零 PIN `INIT_SECURE_CHANNEL` 匹配统一登记库），非 Satochip 则试 Keycard 4.0（判无身份／未设 PIN／无钱包／已有钱包，并对已有身份卡执行零 PIN v2 握手探测）。返回 `model()`、`readiness()`、`satochip_init_state()`、`keycard_state()` 及一次性 `take_satochip_probe()` / `take_keycard_probe()`，返回前关闭通道。 |
| `CardModelInfo` | 卡型确定后、刷卡前使用的规则：`pin_min_length`、`pin_max_length`、`account_types`。 |
| `card_model_info(model)` | 返回卡族模块给出的 `CardModelInfo`；通用层只转发。 |
| `inspect_initialization_card_auto(channel)` → `CardInitInspection` | 初始化会话第一次贴卡的只读识别：同时返回 `model` 与卡片状态（`NeedsSetup` / `NeedsSeed` / `Seeded`），不发 PIN、不开安全通道、不写卡，返回前关闭通道。识别后的贴卡改用 `inspect_initialization_card_for_model`，版本不符即拒绝。 |
| `PendingCardPin::new_for_model(pin, model)` | 按该卡型的 PIN 规则校验并持有一份一次性 PIN；被拒绝时输入字节擦除。`pin_min_length` / `pin_max_length` 只供键盘边界使用，权威判断始终在 Rust。 |
| `CardSessionIdentity::model()` | 本会话锁定的卡型，供壳应用选择文案与页面。 |
| `CardSessionIdentity::identity_public_key()` | 本会话锁定身份的公开压缩公钥，只用于显示；Satochip 即 Authentikey。它不能重建身份，也不参与信任判断。 |
| `WalletSession::has_card_session_pin()` | 当前卡片会话是否仍持有绑定到正在续签的中断交易版本（`tx_revision`）的恢复 PIN。首次建档、打开已存卡片档案、交易导出/拒绝后以及开始新交易时均为 `false`；仅已登记卡片在通过 PIN 验证后中断时暂存为 `true`，授权或续签失败后壳应用查询它决定是否需重输 PIN（[02 第 2.2 节](../02-threat-model.md#22-交易授权与中断续签)）。 |
| `CardResetSession::new_for_model(model)`、`new_auto()` 与 `CardResetProgress` | `new_for_model` 按已知卡型创建（Keycard 与已识别 Satochip）；`new_auto()` 只用于 Satochip，在首次 `inspect` 的只读识别中确定协议版本。进度的 `model` 在识别前为空，识别后携带同一 `CardModel`，并给出总步数（0.12 五轮、0.16 一次）。 |

`CardModelInfo` 的取值：

| 字段 | Satochip 0.12 | Satochip 0.16 | Keycard 4.0 |
| --- | --- | --- | --- |
| `pin_min_length` / `pin_max_length` | 4 / 16 | 4 / 16 | 6 / 6 |
| `account_types` | P2PKH、P2SH-P2WPKH、P2WPKH、P2WSH | P2PKH、P2SH-P2WPKH、P2WPKH、P2TR、P2WSH | P2PKH、P2SH-P2WPKH、P2WPKH、P2TR、P2WSH |

- **`account_types` 是识别后、刷卡前的能力上限**：刷卡前按卡型返回允许的账户类型上限（Keycard 4.0 产品构建已提供 `P2TR`，实体卡兼容性验收状态以 [验收证据](../development/testing/evidence.md#兼容性与验证范围) 为准）。刷卡后根据真实卡片策略（`Capabilities`，[04 第 3.4 节](../04-interfaces.md#34-单签账户类型)）确定实际可用能力，允许有明确协议依据的能力收缩（例如 Satochip 0.16 在 Schnorr 策略关闭或封锁时返回不含 `P2TR` 的能力子集）。禁止超出卡型上限，禁止静默更换用户选择的账户类型。0.12 不含 P2TR，因为该版本没有 Schnorr 策略；因此账户类型页必须在版本识别之后出现。
- **所有卡型都先确认身份再发 PIN**。首贴探针零 PIN 提取或核对身份并关闭通道，锁定后二贴走 `authorize_locked`，先验证新握手再发 PIN。FFI 不提供先发 PIN 的授权入口（[Satochip 协议](satochip.md#3-安全通道与身份确认)）。
- **身份接口与公钥校验**：`model()` 与 `identity_public_key()` 服务于文案与展示；同卡判断、握手核对与账户核对只在 Rust 内完成。`validate_card_identity_key(key)` 用于校验 33 字节压缩 secp256k1 身份公钥格式；产品端不再通过 FFI 导出或扫码导入跨设备卡片身份迁移码。
- **首次添加钱包**：先选卡族，首贴无 PIN 识别卡型并探测身份，关闭通道。选择账户后，二贴先核对锁定身份再授权读取，核对完成即丢弃读取 PIN。
- **交易授权**：已保存钱包使用档案绑定的卡身份，临时钱包使用本次会话锁定的身份。两者均可离线审单，确认后输入本笔 PIN，单次贴卡依次核验身份、验证 PIN、复核完整账户并签名。
- **中断续签**：重贴同卡，重新核验身份、验证 PIN 并复核完整账户，核对预期公钥后只补签未完成项。能否免重输 PIN 以 `has_card_session_pin()` 为准，未登记的临时卡不得跨贴保留 PIN（[02 第 2.2 节](../02-threat-model.md#22-交易授权与中断续签)）。
- **恢复出厂按卡型开放**：Android 只有在卡型有对应重置流程时才展示并允许进入重置，所选卡型原样传给 Rust。Satochip 0.12 与 0.16、Keycard 4.0 各有自己的重置流程，其他卡型不得回退到已有档案。
- **卡片文案由 Android 按卡型选择，Rust 不输出界面文字**：卡族名、首次信任提示与信任说明集中在 `app-android/.../session/CardModelCopy.kt`，按 `CardModel` 穷尽分支；通用页面只传卡型，不写卡族名，未选择卡型的页面也不提任何卡族。Satochip 两版在**识别前**的文案逐字相同，由 JVM 检查 `cardCopyChecks` 逐句守住；识别后允许在识别结果与会话标签里显示协议版本与 Applet 版本。
- **恢复出厂的同卡判断按平台标签**：恢复出厂用 NFC `tag_id` 绑定本次流程的同一张卡，只防普通误换卡，不是密码学身份校验，也不持久化；0.16 另有锁定 Authentikey 核对（[Satochip 恢复出厂](satochip.md#8-恢复出厂)），Keycard 另有完整身份公钥与新 v2 握手核对（[Keycard 恢复出厂](keycard.md#9-keycard-恢复出厂)）。

## 2. 本机卡片身份存储格式

产品端不提供导出或扫码恢复 `PIGEON-KC1:` / `PIGEON-SC1:` 卡片身份迁移码接口；本机统一多卡记录（「我的卡片」）保存完整卡片公钥和登记来源（`BACKUP` / `NFC_SETUP` / `FIRST_USE_CONFIRMED`）。

Android 将统一多卡记录保存在排除系统备份的应用私有目录（`card-identities`），原子替换完整记录集合；V3 与 V4 的共有字段包括卡型（`Keycard4` / `SatochipV0_12` / `SatochipV0_16`）、33 字节完整压缩公钥、保存来源与公开卡片名称 `label`（1–24 个有效字符、无控制字符、UTF-8 最长 96 字节；默认按卡族编号生成 `Satochip #N` / `Keycard #N`）。卡库 V4 在 V3 每条标签后追加一个色槽字节（0–2）。

卡片清单跟随钱包档案已提交的「密码保护」模式：关闭时使用 `card-identities` 与免认证硬件 Keystore 密钥，开启时使用 `card-identities.protected` 与需要用户认证的硬件包装密钥。两种模式均采用 AES-256-GCM 加密和 `HMAC-SHA256` 认证，覆盖包含全部 `label` 字节在内的完整载荷。主进程负责清单解锁和持久化；更新期间保留不含数据的未完成标记，写入后读回并验过认证后才移除。标记残留、认证失败、Keystore 密钥不可用、重复记录、非法名称、未知版本/卡型/来源及损坏数据均明确报错，绝不降级为空库；从未创建清单时才按空列表处理。读取失败后确认重建及开启保护时的认证要求见 [02 第 3.2 节](../02-threat-model.md#32-手机上保存的公开钱包档案)（卡详情交互见[页面流程](../design/page-flow.md#我的卡片)）。移除只更新手机记录，不连接或修改卡。

## 3. 开卡助记词与熵混合

### 3.1 导入助记词与密码短语输入（`oms-card-provisioning`）

- **导入**：仅支持内置键盘逐词传入 BIP39 词序号序列（12 / 24 词）与校验和检查。键盘输入先固定目标词数（默认 12，支持无损扩词：12 切 24 保留全部已输入的词；24 切 12 时若已输入词数 `<= 12` 直接切换并保留已输入词，仅当已输入词数 `> 12` 时须确认并清空，底层由 `CardInitBackupEntry::resize_word_target` 执行），可按位替换已输入的词，填满后不自动校验，用户确认后才检查词数与校验和；导入校验和不符时，Rust 与壳层保留已输入的词序号供用户点按单格修改并再次校验，离开输入页、确认超限截断切换词数、点击清空、校验通过或结束会话仍立即确定性擦除（新建 24 词备份的抄写核考仍保持失败清空重考、不指出错误位置的规则）。
- **密码短语显式步骤**：明确选择不使用或通过 Rust 输入对象（`PassphraseInput`）逐个传入 Unicode 标量。输入修订锁定后用户受控核对，返回修改作废旧确认，新建与恢复都须再次输入。确认时直接将两份不透明句柄与各自的修订令牌交给 Rust 侧（`choose_passphrase_input` / `finish_with_passphrase`），Rust 按输入的原始 UTF-8 字节比对，一致后才规范化并一次性消费派生，不导出 UTF-8 字节数组到壳应用堆，随后核对指纹；不一致时返回 `PassphraseMismatch`，擦除两份输入并保留已校验的助记词供重新输入。恢复提交若返回编码错误 `InvalidPassphrase`，助记词可能已被消费，Android 必须终止并清理本次恢复；新建时该错误仍可重输。秘密显示与清理合同见 [02 第 4 节](../02-threat-model.md#4-秘密处理与生命周期)。
- **写卡材料边界**：`oms-card-provisioning` 仅用于卡片初始化阶段生成 64 字节写卡种子及只读预期账户（不实现 `Signer`，不做日常临时种子签名、SeedQR 扫描与导出、掷骰子 / 拍照熵或 BIP85）。

### 3.2 熵混合与生成入口

- 唯一实现位置：`crates/oms-card-provisioning/src/entropy.rs`，是开卡助记词唯一的随机数入口。
- 算法：

  ```text
  phone32 = getrandom(32 bytes)
  entropy32 = SHA-256("PigeonSigner/bip39-entropy/phone+card/v1" || phone32 || card32)
  mnemonic = BIP39(entropy32)   // 24 words
  ```

  域标签为 ASCII 字面量，不含长度前缀；两段输入长度固定为 32 字节，拼接没有歧义。
- 卡片新生成入口统一为混合 24 词与显式回退 24 词两类（`0.12` 与 `0.16` 共用，不再对外暴露任意词数构造或 `regenerate(word_count)`）：

  | 场景 | 入口 | 熵 | 词数 |
  | --- | --- | --- | --- |
  | Satochip 0.12 / 0.16 或 Keycard 4.0 已取得卡内随机数 | `GeneratedMnemonic::generate_mixed(&ExternalEntropy)` / `regenerate_mixed(&ExternalEntropy)` | 手机 + 卡，SHA-256 混合 | 固定 24 |
  | Satochip 0.12 / 0.16 卡内随机数不可用、用户已确认 | 经 `CardSetupSession::generate_mnemonic()` 在内部以 `PhoneOnlyFixed24` 模式调用 `generate(24)` / `regenerate(24)` | 手机 | 固定 24 |

- 同一域标签与混合函数服务 Satochip `0.12`、`0.16` 与 Keycard `4.0` 的新生成（[Keycard 钱包设置](keycard.md#7-keycard-钱包设置)）：Keycard 4.0 卡内 32 字节来自 `GET CHALLENGE` 且取熵失败不回退；Satochip 两版均支持失败时显式确认回退仅用手机生成 24 词。
- 中间缓冲（拼接输入、哈希输出）使用 `Zeroizing`。哈希引擎内部状态属于上游副本，按 [02 第 4.3 节](../02-threat-model.md#43-内存擦除与剩余风险)第 2 层处理，不宣称已清零。
- 卡内随机数无法由本项目检验质量；`0.12` `0x9A` 的签名可防传输层替换与重放，`0.16` `0x30` 无响应 MAC。在手机 CSPRNG 正常、新鲜熵未泄露且 SHA-256 安全假设成立时，固定、重复或恶意卡输入不应削弱生成结果。不把“任一来源可靠”写成无条件的 256 位强度保证；卡内熵不构成手机或 App 被攻破后的保障，也不证明卡内随机性。
- 手机 `getrandom` 报错时，首次生成与重新生成均失败关闭，擦除本次中间缓冲；重新生成失败后不恢复旧助记词或沿用旧熵。不得仅用卡内随机数生成，也不得以全零、缓存或其他替代手机输入继续。仅当 Satochip 卡内取熵不可用或获取失败，且用户明确确认本轮回退时，才能单独使用正常的手机随机源。
- **构造与域标签隔离**：仅在卡熵不可用且用户明确确认后，允许由 `CardSetupSession::generate_mnemonic()` 内部构造 `PhoneOnlyFixed24`；域标签与 `ExternalEntropy` 直接构造仅限于 `oms-card-provisioning/src/entropy.rs`、`src/secret.rs`，接收零化缓冲的公开工厂仅限 FFI 组装与指定开卡生成测试调用。
- 混合路径的 24 词与来源约束在 Rust 对象整个生命周期中执行：`CardInitGeneration` 只保留两种固定 24 词模式（`Mixed` 手机 + 卡熵，以及 `PhoneOnlyFixed24` 仅 Satochip 显式确认后由 `CardSetupSession::generate_mnemonic()` 经 crate 内部 `new_from_setup` 构造，不再对外公开可传 `None` 的构造器）。Keycard 对外公开构造器 `CardInitGeneration::new_mixed(entropy)` 要求必填一次性 `CardEntropyHandle`（非 `Option`），取熵失败只能重贴，在接口层面杜绝跳过卡片随机；`regenerate_mixed()` 仅在 `PhoneOnlyFixed24` 模式下允许重抽 24 词，`Mixed` 模式下拒绝且不修改已有生成状态。

## 4. 跨卡族 PIN 修改与 Keycard PUK 解锁

入口约束见[页面流程](../design/page-flow.md#7-卡片管理与重置)（仅从已保存卡片详情发起；「核验其他卡」只读不记卡；未保存的已锁定 Keycard 无顶层 PUK 解锁入口）。

Satochip（`0.12` / `0.16`）与 Keycard `4.0` 共用统一的 `oms-ffi` 会话对象 `CardCredentialSession`，先单贴零 PIN 探测卡片状态与身份，再在本地完成两次新 PIN 核对，最后单次发送变更命令。从已保存卡片详情发起的凭据管理和重置均按目标卡型直接选择对应 Applet，只运行该卡族的识别流程；目标 Applet 缺失时拒绝操作。凭据管理继续核对登记卡型与完整身份公钥，重置按相应卡型的既有身份核验规则执行。

变更命令分别见 [Satochip 修改 PIN](satochip.md#7-修改-pin)和 [Keycard 修改 PIN 与 PUK 解锁](keycard.md#10-修改-pin-与-puk-解锁)。

**`CardCredentialSession` 与结果未知处理**：

- 首贴 `probe_card_for_model` 按目标卡型只读识别并返回 `CardCredentialProbe`（卡型、初始化与写种标志、PIN 锁态与剩余次数、Keycard PUK 剩余次数、`pinRules`、完整公开身份与登记匹配状态）。输入阶段通过 `stage_old_pin`、`stage_puk`、`stage_new_pin`、`confirm_new_pin` 与 `stage_verify_new_pin` 将每次键盘提交立即移交 Rust `Zeroizing` 内存并在 Rust 内执行常数时间比对，壳应用不跨页持有秘密字段。
- `submit_on_card` 最多发送一次变更命令。Rust 在发送前将操作和已核验的卡片身份一起记录在当前会话中。取消或 B 级失焦先于此步骤时清空凭据并阻止发送。命令可能已发出时，取消、失焦、掉卡、超时或无法确认的响应都进入 `UNKNOWN_OUTCOME`，且禁止重发。Keycard 经认证的明确拒绝仍按拒绝处理。Satochip 改密命令的异常响应按结果未知处理，剩余次数须重新读取。
- Android 根据 Rust 的状态显示未提交、成功或结果待核对。结果待核对时提醒用户保留新 PIN。先通过 `check_unknown_outcome_status` 核对同卡及剩余次数，零 PIN 读取且不消耗尝试次数。卡未锁定时，用户可手工输入候选新 PIN 调用一次 `verify_new_pin_once`，错误输入可能消耗一次机会。只读结果不能确认 PIN 已改变。凭据按 B 级规则清理，待核对状态仅保留在当前会话。

**固定向量**：[`test-vectors/satochip/change-pin-vectors.json`](../../../test-vectors/satochip/change-pin-vectors.json) 与 [`test-vectors/keycard/pin-manage-vectors.json`](../../../test-vectors/keycard/pin-manage-vectors.json) 分别由各自生成器核对 Applet 与官方 SDK 源码后导出固定。

## 5. 写卡中断后的只读核对

普通失焦后按 [02 第 4.4–4.5 节](../02-threat-model.md#44-进程交接与初始化返回)交接公开核对信息。两个卡族通过 `verify_interrupted_card_write` 只读核对已冻结网络、目标身份与完整预期账户。该入口不接收种子，也不持有任何写入授权。

同一前台会话内的中断规则分别见 [Satochip 初始化与写卡](satochip.md#5-初始化与写卡)和 [Keycard 钱包设置](keycard.md#7-keycard-钱包设置)。
