# Pigeon Signer：Satochip 协议

> **读者**：实现和审查 Satochip 卡片后端、FFI 与真卡测试的开发者、Agent 和审计方。

签名计划、账户匹配遵循 [04 接口与规范](../04-interfaces.md)，跨卡族模型、身份存储、混熵与凭据会话遵循[卡片公共接口](card-interface.md)，安全边界见 [02 第 5 节](../02-threat-model.md#5-satochip-安全边界)，已测组合见 [验收证据](../development/testing/evidence.md#兼容性与验证范围)。

## 1. 支持版本与协议来源

规范覆盖 **0.12 / Applet 0.5** 与 **0.16 / Applet 0.1**。两版均由 `oms-signer-satochip` 实现，仅依赖 `CardChannel` trait（桌面由 `oms-pcsc` 实现，Android 由 `IsoDep` 实现）；不实现重置种子、2FA 与卡标签设置（需用外部工具）。

- **已移除命令（0.16）**：`0x6F`、`0x71`、`0x6E`、`0x40`、`0x48`、`0x74`、`0x75` 在 0.16 返回 `0x9C26`，本项目不使用。
- **MuSig2（0.16）**：固定版本提供 `Musig2GenerateNonce (0x7E)` 与 `Musig2SignHash (0x7F)`，属 n-of-n 基础方案，不能替代任意 2-of-3 阈值签名，本项目不使用亦不纳入多签能力。
- **NDEF Applet（0.16）**：0.16 卡上另有 NDEF 应用，系统读卡可能弹出浏览器打开 `satochip.io`；App 前台 reader mode 启用 `FLAG_READER_SKIP_NDEF_CHECK` 不受影响。

**协议与参照实现**：

| 项目 | 语言 | 用途 |
| --- | --- | --- |
| [SatochipApplet](https://github.com/Toporin/SatochipApplet) | Java Card | 卡端真相：命令字节布局、SW 错误码、通道推导与策略逻辑（0.16 依据固定提交 `048d789af6581d0391a1581358f28db0c4915230` 的 `Satochip.java`、`SecureChannel.java` 与 `CHANGELOG.md`） |
| [pysatochip](https://github.com/Toporin/pysatochip) | Python | 可读参照实现（`SecureChannel.py`、`CardConnector.py`）与桌面独立裁判 |
| [Satochip-Java](https://github.com/Toporin/Satochip-Java) | Java | NFC 超时与重连处理参考 |
| [SatochipSwift](https://github.com/Toporin/SatochipSwift) | Swift | iOS CoreNFC 接法参考 |

匹配源码、摘要与字段级向量见 [`test-vectors/satochip/`](../../../test-vectors/satochip/README.md)。

## 2. 卡片识别与状态解析

后端定义专属 `CardProfile { V0_12, V0_16 }`（不进入 `oms-signer-api`），由只读识别步骤唯一确定并贯穿当次贴卡的全部解析；签名、初始化和恢复出厂共用同一个状态解析器。

- **识别规则**：发送明文 `SELECT`（Satochip AID），不发 PIN、不建安全通道、不写卡，结束即关闭通道。

| 项目 | 0.12 / Applet 0.5 | 0.16 / Applet 0.1 |
| --- | --- | --- |
| `SELECT` 响应 | 空数据 + `0x9000`，须再发 `GET_STATUS` | 直接返回与 `GET_STATUS` 相同的 18 字节状态 |
| 状态字节长度 | 12 字节 | 18 字节：`[0..4]` 版本；`[4..8]` PIN0、PUK0 剩余次数（`[6]`、`[7]` 固定 0）；`[8]` 2FA；`[9]` 已写种子；`[10]` 已 setup；`[11]` 需安全通道（恒为 1）；`[12]` NFC 策略；`[13..18]` Schnorr / Nostr / Liquid / MuSig2 / 随机数策略（0 启用、1 禁用、2 封锁） |
| NFC 策略禁用或封锁 | 无该字段 | 非接触 `select()` 抛出 `0x9C48`（SW 不区分关闭或封锁） |

- 其他组合、长度、版本或字段取值一律返回 `UnsupportedProtocol` / `UnsupportedApplet` / `InvalidResponse`。
- **会话与跨卡族锁定**：Android 识别或手动选中的 `CardModel` 作为“预期档案”传入会话；后续贴卡档案不符时在发送 PIN 前拒绝（`VersionMismatch` / `ProfileMismatch`）。跨卡族探测由 `oms-ffi` 的 `CrossFamilyCardProbe`、`identify_card_for_management` 统一完成（[卡片公共接口](card-interface.md#1-卡片模型与卡型规则)）。初始化和恢复出厂各自在首次只读 `inspect` 贴卡中自动定档（`inspect_initialization_card_auto` / `CardResetSession::new_auto()`），不额外增加贴卡。
- **未认证边界**：`SELECT` 与 `GET_STATUS` 均未受通道响应认证保护，只能用于选择规则集、提示或拒绝，不能单独证明卡配置、身份或状态真实性。

## 3. 安全通道与身份确认

手机生成 secp256k1 临时密钥对发起 `INIT_SECURE_CHANNEL`（明文）；卡返回临时公钥及握手签名。双方用临时密钥完成 ECDH，推导 AES-128 密钥与请求 MAC 密钥。`Authentikey` 用于验证握手签名、核对卡片身份。后续命令加密装入 `PROCESS_SECURE_CHANNEL`。密码学原语来自 `secp256k1`（ECDH）与 RustCrypto（`aes`、`cbc`、`hmac`、`sha1` / `sha2`）；SHA-1 仅用于旧协议请求 MAC 互通，不用于交易摘要或签名安全判断。

| 项目 | 0.12 / Applet 0.5 | 0.16 / Applet 0.1 |
| --- | --- | --- |
| `INIT_SECURE_CHANNEL` 响应 | `[x \| 自签名 \| authentikey 签名]` | 末尾追加 `[coordx_size(2) \| authentikey_coordx(32)]`，须正好到达响应末尾；用坐标与签名无歧义恢复 `Authentikey` 并验签 |
| 身份读取命令（`0x73`/`0xAD`/`0x98`） | 需要先过 PIN；未登记卡的首贴身份不用这些命令，改由两次握手签名恢复 | 不需要 PIN（未写种子时 `0x73` 返回 `0x9C14`）；初始化、重置等流程用 `0xAD` 交叉核对身份 |
| 新建安全通道对 PIN 的影响 | PIN 状态保留到 deselect | 注销 PIN 并关闭旧通道（需 PIN 的操作在新通道内重新验证） |
| 客户端请求 | 随机 IV、长度、AES-CBC 密文与 HMAC-SHA1 | 相同 |
| 卡片响应 | 只有随机 IV、密文长度与 AES-CBC 密文，**无响应 MAC** | **仍无响应 MAC** |
| 无数据响应（`VERIFY_PIN`、`SETUP`、`0xFD`） | 仅外层 `0x9000`，无加密信封 | 相同 |

- **`BIP32_GET_AUTHENTIKEY`（`0x73`）响应**：仅含 `x_coordinate_length(2)=32 || x_coordinate(32) || signature_length(2) || self_signature(DER)`，须验证签名并从 32 字节 X 坐标恢复压缩公钥，不得按 64 字节未压缩点解析。
- **添加钱包时的身份探测与账户读取**：首贴（`SatochipIdentityProbe`）在同一连接内完成识别与零 PIN `INIT_SECURE_CHANNEL`，用本机登记库同卡型全部候选 `Authentikey` 验签握手。命中已登记卡直接锁定公钥，二贴走 `authorize_locked`（先验新握手再发 PIN）；未命中时在零 PIN 下恢复自报 `Authentikey`，用户确认后同样走 `authorize_locked`。同一会话后续全部通道必须先验锁定 `Authentikey` 再发 PIN。卡片 `Authentikey` 与 BIP32 主密钥指纹互不替代。
- **`0.12` 首贴恢复身份**：握手响应不带 `Authentikey` 坐标，单个 ECDSA 签名会恢复出多个候选公钥。未命中登记库时，在同一连接内用新的临时公钥再发一次 `INIT_SECURE_CHANNEL`，对每次响应的 `Authentikey` 签名分别恢复候选并逐个验签，取两组交集。恰有一个公钥时采用；为空（两次身份不同）或多于一个（如同一响应重放）时返回协议错误并关闭通道，不自动重试，也不改为先发 PIN。命中登记卡只需一次握手。首贴只读，不发送 PIN。`0.12` Applet 不限制连续握手，后一次握手替换前一次会话；依据为固定源码，实体卡验收状态见 [验收证据](../development/testing/evidence.md#兼容性与验证范围)。
- **无响应 MAC 补偿与失败关闭**：每次重新贴卡须重建安全通道，会话密钥与 IV 不跨贴复用。不得把无 MAC 响应称为已认证；须验证所有内嵌签名（握手、`Authentikey`、派生子公钥自签名、`0x9A` 挑战签名）及精确长度、填充、数据结构与外层 `SW == 0x9000`：
  - `0x73`/`0xAD`/`0x6C`、`0x6D`（链码与公钥）、`0x7C`（Schnorr tweak）、`0x7A`/`0x7B`（ECDSA / Schnorr 签名）与 `0x98`（与 `0xAD`/`0x73` 交叉核对）：即便翻转 `IV[0..12]` 通过 CBC 解密与 PKCS#7 填充检查，仍由内嵌签名、预期身份／xpub 比对与 `oms-core` 独立验签拦截。
  - `SELECT`/`GET_STATUS`、恢复出厂、`VERIFY_PIN`/`SETUP` 的 `SW` 无响应认证，仅作失败关闭与禁止静默降级。
  - 任一信封、计数器、解密或验签错误当场关闭通道、零化会话密钥且不自动重试；`InvalidEnvelope`、`Counter`、`Decryption` 统一收敛为 `InvalidResponse`（签名边界见 `SignerError::Internal`），不暴露解密或填充 Oracle 差异。

## 4. 账户读取与签名

添加钱包时按[第 3 节](#3-安全通道与身份确认)完成身份绑定和首次账户读取。对已保存钱包和临时钱包，每笔交易审核确认后，在同一次贴卡中执行以下步骤。

1. 明文 `SELECT`（0.12 追加 `GET_STATUS`），核对卡型、已 setup、已写种子、未启用 2FA，0.16 还核对 NFC 策略为 0。
2. 用 `INIT_SECURE_CHANNEL` 建立新通道，先用锁定的 `Authentikey` 验证握手签名。失败立即关通道，不发 PIN。已锁定身份的签名流程无需另发 `0xAD`。
3. 在通道内发送一次 `VERIFY_PIN`（`P1=0x00`），核对实际脚本能力，通过 `get_account` 读取并复核完整账户。按计划逐条派生、核对预期公钥并签名。

中断续签时须重新贴卡，重复上述身份、PIN 和账户核对，只补签未完成条目。恢复 PIN 的条件见 [02 第 2.2 节](../02-threat-model.md#22-交易授权与中断续签)。

| 命令 | 用途与双版本要点 |
| --- | --- |
| `VERIFY_PIN`（`0x42`） | 验 PIN，成功仅外层 `0x9000` 无数据；0.12 中 `P1` 为 PIN 编号，0.16 中 `P1` 必须为 `0x00` |
| `BIP32_GET_EXTENDED_KEY`（`0x6D`） | 按路径派生扩展公钥；0.12 响应返回链码、子公钥 x 坐标、子公钥自签名与 `Authentikey` 签名，须验双签名并从自签名恢复奇偶位，不得信任未验证 x 坐标。0.16 响应格式相同 |
| `SIGN_TRANSACTION_HASH`（`0x7A`） | 对 32 字节哈希 ECDSA 签名；0.16 不保证低 S，客户端执行 `normalize_s` 后验签 |
| 0.16 BIP86 Schnorr（`0x7C` / `0x7B`） | 每条均在同次贴卡内先派生、再 `0x7C`（`FF/00`，数据 `00`）然后 `0x7B`（`00/00`，32 字节摘要），不复用掉卡前派生状态；Schnorr 策略关闭或封锁时拒绝 |

- **派生缓存与 `0x9C13`**：0.12 卡内缓存已派生路径（测性能须换不同路径）；0.16 派生密钥只存活于本次连接，断开后用 `P1=0xFF` 签名返回 `0x9C13`，因此每条签名前必须在同一次贴卡内先派生、核对预期公钥再签名。`0x9C13` 按协议失败结束通道，不自动重试。
- **独立验签**：所有返回签名均由 `oms-core` 按预期公钥独立验签（[架构不变量](../../../AGENTS.md#架构不变量违反任何一条即为缺陷)），BIP86 使用 core 独立计算的输出公钥（[04 第 3.4 节](../04-interfaces.md#34-单签账户类型)）。

## 5. 初始化与写卡

初始化独立于 `Signer`、`oms-core` 与签名状态检查：`oms-signer-satochip` 只接收 64 字节种子、用户 PIN 与预期账户公开信息（不依赖 `bip39`），由 `oms-ffi` 组装，壳应用只得词序号、进度与公开结果。不发送个人化命令（`0x92`、`0x94`、`0x99`）、出厂证书命令（`0x93`）、重置种子、2FA 与卡标签命令。

| 命令 | INS | 用途与双版本要点 |
| --- | --- | --- |
| `SETUP` | `0x2A` | 以出厂默认 PIN 授权，写入用户 PIN0、手机随机生成的 PUK0 与 PIN1/PUK1 及内存与 ACL 参数；0.16 忽略默认 PIN 与 pin1/ublk1 字段，PIN/PUK 重试次数须在 1–16 之间，只读到 PUK 为止 |
| `EXPORT_PKI_PUBKEY` | `0x98` | 读取 65 字节未压缩 `Authentikey`（0.12 需 PIN，0.16 免 PIN） |
| `EXPORT_AUTHENTIKEY` | `0xAD` | 读取 `Authentikey`（0.12 需 PIN，0.16 免 PIN） |
| `BIP32_IMPORT_SEED` | `0x6C` | 写入 64 字节 BIP39 种子（passphrase 已并入；需 PIN；已有种子返回 `0x9C17`；0.12 允 0–64 字节，0.16 允 16–64 字节） |

两版共用同一个前台授权范围；设置、取熵与写卡各用独立贴卡通道，PIN 与锁定身份只保留在本次 Rust 初始化会话中（不保持 NFC 连接、不持久化）：

| 阶段 | 状态、命令与授权顺序 | 秘密与结果处理 |
| --- | --- | --- |
| 设置卡片 | `SELECT`（0.12 含 `GET_STATUS`）→ 安全通道 → 必要时 `SETUP`（未 setup 设新 PIN，已 setup 未写种输已有 PIN）→ `VERIFY_PIN` → 核对 `0x98`、`0xAD` 与握手身份（不取熵） | 锁定 `Authentikey`、默认卡名静默记入「我的卡片」、保留会话 PIN 并关通道；已有种子的卡拒绝写入 |
| 点击生成 / 导入 | 导入已有备份（12/24 词，见[卡片公共接口](card-interface.md#31-导入助记词与密码短语输入oms-card-provisioning)）不取卡熵；生成新助记词（固定 24 词）见[第 6 节](#6-卡片随机数) | 助记词页返回来源选择不清 `SETUP`，但清本轮助记词、显示缓冲、校验、passphrase、写卡材料及卡熵，保留 PIN 与身份 |
| 确认写卡 | 确认后新贴卡 → 验锁定身份握手 → 自动 `VERIFY_PIN` → `IMPORT_SEED`（拒绝未 setup 卡，不得发 `SETUP`） | PIN 授权只转移一次；成功响应经核对锁定 `Authentikey` 后立即擦除种子 |
| 独立读回 | 按冻结网络派生（主网 `m/84h/0h/0h`，Signet `m/84h/1h/0h`）及其 `/0/0` 子公钥，与 `oms-card-provisioning` 独立派生结果逐字节比对（指纹只作展示） | 一致后按 [02 第 4 节](../02-threat-model.md#4-秘密处理与生命周期)清理秘密并退出 `:session` 进程 |

**并发与中断规则**：同一时刻最多一条卡片命令在途；重复点击／回调不得并发写入；取消后的迟到响应丢弃。固定 Applet 的 `SETUP` 先改持久字段最后置 setup 标志，未 setup 时 `GET_STATUS` 的 PIN 次数恒为 0：

- `SETUP` 发出前掉卡：重新贴卡从头开始。发出后未收到响应：不自动重发、不轮试默认 PIN 与用户 PIN；重贴若已 setup 按“已 setup、未写种子”继续，若仍未 setup 视为可能部分写入并停止提示外部诊断。
- `IMPORT_SEED` 发出后未收到响应：结果未知，仅当前前台会话保留待写种子；重贴须验锁定身份握手并 `VERIFY_PIN`，报告为空才允许本次续写，已有种子则只读核对，不符即停止。普通失焦清理种子并退出，仅在主进程内存接续目标公开身份与预期账户供重输 PIN 后只读核对（[卡片公共接口](card-interface.md#5-写卡中断后的只读核对)）。
- `IMPORT_SEED` 成功响应核对后种子已擦除，此后中断仅允许重贴同卡只读核对。

## 6. 卡片随机数

两版均在用户每次显式点击生成新助记词时，新贴卡用锁定 `Authentikey` 验握手、自动 `VERIFY_PIN` 后读取 32 字节卡内随机数，不复用上一轮熵，与手机 32 字节 CSPRNG 按[卡片公共接口](card-interface.md#32-熵混合与生成入口)的域标签 SHA-256 混合生成固定 24 词。

| 项目 | 0.12 / Applet 0.5 | 0.16 / Applet 0.1 |
| --- | --- | --- |
| 命令 | `CHALLENGE_RESPONSE_PKI`（`0x9A`），传入 32 字节主机挑战（需已 setup 与 PIN0） | `GET_RANDOM`（`0x30`），`P1=0x20`、`P2=0`（约定编码，固件不校验 P2；需已 setup、已验 PIN、随机数策略启用） |
| 响应与校验 | `random32 \|\| sig_len(2) \|\| DER_sig`，长度精确且用锁定 `Authentikey` 对 `"Challenge:" \|\| random32 \|\| host_challenge` 验 ECDSA-SHA256 签名防篡改与重放 | 解密后正好 32 字节；**无响应 MAC 或内嵌签名**，篡改 `IV[0..12]` 可静默改写解出字节，完整性依赖手机 CSPRNG 混熵兜底 |
| 功能不可用判定 | 12 字节状态无策略位；`0x6D00`/`0x6A81`/`0x9C4A` 按功能不可用 | 状态策略为 `1`（禁用）或 `2`（封锁）时不发 `0x30`；策略启用却返回 `0x9C4A` 按功能不可用（未授权返回 `0x9C06`） |

- `0x9C4B`、`0x9C06`、`0x9C21`、长度／解密／验签错误及其他非预期 SW 进入获取失败，不静默降级；只有在卡内取熵不可用或获取失败、会话仍有效且用户明确确认本轮回退后，才允许仅用手机随机源生成 24 词。确认不跨轮次，再次生成仍须先尝试贴卡。缺少 PIN 等前置条件不满足时不得进入回退确认，取熵尚未返回结果时也不得提前确认。错卡、版本不符等终止性错误须结束授权，不得转入回退。
- 掉卡、超时、`Transport` 等通信失败保留会话 PIN 并允许主动重试；非通信取熵失败擦除 PIN，后续重试或写卡需重输，不能改变锁定身份。每次贴卡最多提交一次 PIN。
- `CardRandom` 与 `ExternalEntropy` 集中于各自 `secret` 模块（`Zeroizing`、无 `Clone`、`Debug` 脱敏、有 Drop 擦除测试），一次性消费，主动清理不依赖 GC。

## 7. 修改 PIN

跨卡族会话与结果未知处理见[卡片公共接口](card-interface.md#4-跨卡族-pin-修改与-keycard-puk-解锁)。

**Satochip `CHANGE_PIN`（`INS 0x44`）**：

- APDU 为 `CLA=0xB0, INS=0x44, P1=0x00, P2=0x00`（经 `PROCESS_SECURE_CHANNEL` 加密发送），载荷 `[old_len(1) || old_pin || new_len(1) || new_pin]`，长度规则与用户 PIN 一致为 4–16 字节。
- 成功响应为空数据 `0x9000`（**无响应 MAC**）；错误状态字包括 `0x63C0 | remaining`、`0x9C02`（PIN 错误且无细化剩余次数时按卡状态收口）及 `0x6983`（PIN 已锁定）。Satochip 在 PIN 锁定后不支持应用内 PUK 解锁。
- **两版卡片**：首贴零 PIN 验证或抽取 `Authentikey`；二贴输入旧 PIN 与新 PIN 后先以同一 `Authentikey` 验证新握手，通过后顺序发送 `VERIFY_PIN` 与一次 `INS 0x44`。

## 8. 恢复出厂

独立于初始化与 `Signer`，仅支持未启用 2FA 的卡（允许已有种子或 PIN 锁定，空白卡无需重置），无需旧 PIN 或 PUK。安全决策与不可逆说明见 [02 第 5.2 节](../02-threat-model.md#52-卡片恢复出厂)。`CardResetProgress` 对 0.12 报总步数 5、对 0.16 报 1（自动定档识别前 `model` 为空、`total_steps` 为 0）。

| 项目 | 0.12 / Applet 0.5（五轮明文） | 0.16 / Applet 0.1（单次加密） |
| --- | --- | --- |
| 识别与锁定 | `SELECT` + `GET_STATUS`，记录会话内非空 NFC `tag_id` 防误换卡（非密码学认证） | `SELECT` 得 18 字节状态 → `INIT_SECURE_CHANNEL` → 恢复 `Authentikey` 并与免 PIN `0xAD` 核对后锁定，同时记录 `tag_id` |
| 重置命令 | 连续五次重新供电，每轮仅发 `SELECT` 与明文 `B0 FF 00 00`（不经安全通道；禁止插入 `GET_STATUS`/握手/PIN 以免打断计数） | 核对 `tag_id` → `SELECT` → `INIT_SECURE_CHANNEL` 用锁定 `Authentikey` 验握手 → 记录“结果未知”→ 通道内发一次 `B0 FD AA 55`（明文 `0xFF` 被拒） |
| 预期响应 | 仅接受空数据及依次 `FF04`、`FF03`、`FF02`、`FF01`、`FF00`（本流程对 `0x9000` 规则的局部例外）；每轮关通道等待平台移卡通知与约 1 秒防抖后再继续 | 外层 `0x9000` 且无响应数据 |
| 完成核验 | 最终 `FF00` 后另起贴卡执行 `SELECT` + `GET_STATUS`，要求 `setup=false`、`seeded=false`、`2FA=false` | 同次贴卡发送明文 `GET_STATUS`，要求 `setup=0`、`seeded=0`、`2FA=0` |

**两版共同中断规则**：发送前记录“可能已修改”；掉卡、超时、读回失败或取消不自动重发，进入“待只读确认”，只允许另起贴卡只读检查（仍已设置须重新识别并确认后才能再试）。普通失焦通过 `CardResetSession.interrupt` 撤销授权并关闭 NFC，待在途收尾后读取最终 outcome。同时最多一个操作，迟到回调丢弃，进度不持久化。

## 9. 错误映射与中断处理

- **PIN 会话与供电**：断连或超时后同通道内不自动重验 PIN，映射到可续签中断（`CardChannelFailed`），是否重输 PIN 按 [02 第 2.2 节](../02-threat-model.md#22-交易授权与中断续签)；连续派生加签名可能触发 `TagLostException`，须在实机与卡片组合上实测。
- **上下文限定**：`0x9C4B` 来自修改已封锁功能的 `setFeaturePolicy()`、`0x9C49` 来自修改已封锁 NFC 的 `setNfcPolicy()`（本项目均不发送）。关闭与封锁细分仅来自状态字段，不能从 `GET_RANDOM` 或 `SELECT` 的 SW 推断。

| SW / 情况 | 映射与处理 |
| --- | --- |
| `SELECT` 的 `0x9C48` | `NfcDisabled`：NFC 不可用，需用读卡器和外部工具处理；SW 不区分关闭或封锁 |
| `GET_RANDOM` 的 `0x9C4A` | 功能不可用，走显式手机回退；关闭／封锁仅按状态字段细分 |
| `SELECT` 的 `0x9C49`、`GET_RANDOM` 的 `0x9C4B` | 固定版本对应命令的非预期 SW，失败关闭；不能当作已封锁证据 |
| `0x9C13` | 派生密钥已失效，按协议失败结束通道 |
| `0x9C26` | 命令已废弃，内部错误（本项目不应发送） |
| 0.16 状态长度、取值或握手尾部不符 | `InvalidResponse`，结束通道 |
| 实际档案与所选版本不符 | `VersionMismatch`（不支持的配置为 `UnsupportedVersion`），发送 PIN 前拒绝 |
| 后续贴卡握手无法用锁定 `Authentikey` 验证（0.12 / 0.16） | 会话层 `InvalidCardIdentity`，发送 PIN 前拒绝并结束通道 |
| 后续贴卡读取账户与当前钱包 5 项任一不符 | 会话层 `CardWalletMismatch`，结束通道、清除会话 PIN，保留原钱包 |
| 后续贴卡读取账户掉卡、超时或传输失败 | `CardChannelFailed`，按可续签中断处理（PIN 留存限 [02 第 2.2 节](../02-threat-model.md#22-交易授权与中断续签)） |
