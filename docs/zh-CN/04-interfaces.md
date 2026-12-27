# Pigeon Signer：接口与规范

> **读者**：实现时逐条对照的开发者与 Agent；核对实现是否符合约定的审计方。

本文规定公共签名契约、平台抽象与交易／钱包规范。相关专题已拆分为独立文档：

- 二维码格式与扫描预算：[二维码与数据交换](protocols/qr-codes.md)
- 跨卡族模型、身份存储、开卡混熵与凭据管理：[卡片公共接口](protocols/card-interface.md)
- 卡片命令、安全通道与版本差异：[Satochip 协议](protocols/satochip.md)、[Keycard 协议](protocols/keycard.md)
- Android 界面语言与回退矩阵：[Android 界面本地化](development/android-localization.md)

## 1. Signer 契约

契约只回答三个问题，不多。它的形状按卡片后端的需要设计，保留卡片需要的中断和续签能力，以保持后端无关的调用方式（产品端仅组装硬件卡后端；`oms-signer-seed-testing` 中的软件签名器仅用于桌面开发与回归裁判）：

| 职责 | 接口要点 | 硬件卡模式 |
| --- | --- | --- |
| **身份与能力** | 后端标识；支持的签名算法（ECDSA / Schnorr）；支持的脚本类型 | 0.12 三类 ECDSA；0.16 依策略增加 BIP86 Schnorr（第 3.4 节）；Keycard 4.0 支持三类 ECDSA 与 BIP86 Schnorr |
| **账户公开信息** | `get_account(path) → xpub + 主密钥指纹`。用于建立当前钱包，以及签名授权时核对后端账户与当前钱包一致（第 3.3 节）。core 不能以任何方式索取种子或私钥 | 卡内派生 |
| **按计划签名** | 输入：core 生成的签名计划（每个输入的派生路径、签名哈希、预期公钥、签名算法）；输出：**逐条返回**的签名结果（成功、失败原因、尚未处理），支持取消。后端可以在任意位置停止，core 在当前会话内记录已验证的进度，再次调用时只传入未完成的条目 | 逐输入往返，可能在中途断连 |

配套规则：

- 签名对 UI 是**异步且逐条**的。`Signer::sign` 本身是阻塞方法，在调用线程执行并通过 `SignProgressListener` 逐条报告结果、检查取消令牌；FFI 的 `Transaction.sign` / `resume` 同样是阻塞工作调用。Android 在后台协程执行，FFI 通过 `TransactionObserver` 回报 core 已验证的进度；UI 线程不执行阻塞签名。
- 契约中的所有类型由 `oms-signer-api` 定义；不暴露 `bitcoin` crate 对象、`IsoDep`、`pcsc` 或任何平台类型。
- **后端的交互页面不属于 signer-api**。core 的流程状态机在"需要授权"和"签名中"两个节点发出"控制权在后端"的状态；壳应用把硬件卡后端映射到 PIN 与贴卡页面。卡片 PIN、首次身份绑定和重新贴卡由 FFI 与壳应用协调，保持既有 Signer 契约。
- 后端返回的每个签名都由 core 用预期公钥独立验签，通过后才记为已完成并写入 PSBT；后端不被信任会自我校验。
- 后端有权拒绝签名：授权失败、状态不受支持、公钥与计划不符、内部错误。后端只能拒绝，不能放行 core 未批准的内容。
- 契约对着测试种子替身、Satochip（对照 pysatochip 的 `CardConnector` 与 SatochipApplet 命令集核对）与 Keycard（对照 keycard-go / status-keycard-java 核对）三个具体对象设计。

### 1.1 签名流程状态机

框内授权与签名环节在单次贴卡窗口中连续执行，其余状态与计划锁定由 `oms-core` 掌握。用户先离线完成审核并调用 `Flow::confirm()` 锁定不可变的 `confirmed_plan` 进入 `Authorizing`（FFI 对应 `SignState::Authorizing`）；在尚未产生任何已验签签名（`verified.is_empty()`）前，可调用 `Flow::cancel_authorization()` 清空已确认计划安全退回 `Review`。卡片后端在同一次贴卡连接内先后执行零 PIN 锁卡握手、单次 PIN 验证、`get_account` 完整账户比对与逐条签名。"已中断"到"授权"的回边即同一交易版本的会话内续签（`tx_revision` 绑定），由故障注入的测试种子后端及两类卡片模拟器共同验证；掉卡、超时与传输失败（`Transport`）保留已通过验签的项，重新贴卡并复核账户后只签未完成项；PIN 拒绝、身份或账户不符等裁决性错误直接拒绝并擦除 PIN。

```mermaid
stateDiagram-v2
    state "导入" as import
    state "审核" as review
    state "签名计划已锁定" as plan
    state "合并与验签" as merge
    state "导出" as export
    state "拒绝" as reject
    state "已中断（当前交易可续签）" as paused
    state "单次授权与签名（同连接四步）" as backend {
        state "授权（①握手验身份 ②单次PIN ③get_account完整复核）" as auth
        state "签名中（④逐条签名，core 独立验签）" as signing
        auth --> signing
    }
    [*] --> import: 扫码 / 文件
    import --> review: 验证通过
    import --> reject: 验证失败
    review --> plan: confirm() 确认并绑定计划
    plan --> review: cancel_authorization() 退回（零已验签）
    review --> [*]: 用户取消
    plan --> auth: 提交卡片 / 后端通道
    signing --> merge: 全部输入完成
    signing --> paused: 通信中断（保留未完项）
    auth --> paused: ③账户读数通信中断
    paused --> auth: 重贴同卡（复核完整账户）
    paused --> paused: 普通退后台（清除 PIN，保留已验签进度）
    paused --> [*]: 取消 / 进程退出
    merge --> export: 验签通过（立即焚毁 PIN）
    merge --> reject: 验签或账户失败（立即焚毁 PIN）
    export --> [*]
    reject --> [*]
```

## 2. 平台接口

以下 trait 由 Rust 定义，用于隔离平台，只传递字节与项目自定义类型；桌面 `oms-pcsc` 适配器见 [03 第 3.2 节](03-architecture.md#32-桌面与测试隔离)。当前 `oms-ffi` 为 `QrCodec`、`CardChannel` 提供外部回调桥；`QrScanner` 是 core 的抽象契约，Android 扫描组件目前通过 `QrSession.receive` 交付公开帧。尚无 iOS 工程，平台适配选型启动时核实。

| trait | 定义位置 | 职责 | Android 实现 | 桌面实现 |
| --- | --- | --- | --- | --- |
| `QrCodec` | `oms-core` | 动态二维码帧 ↔ 载荷字节：UR 的分帧编码与重组、BBQr 的重组与解压（算法由实现承担，core 只管理流程状态与资源上限）。单帧格式与 Specter 分帧格式由 core 自行处理 | Hummingbird（UR）；BBQr 用 Kotlin 实现，解压用 `java.util.zip.Inflater` | 桌面工具不需要；`oms-cli` 直接读写 PSBT 文件 |
| `QrScanner` | `oms-core` | 向 core 推送已识别的二维码文本帧。只用于公开数据（手机相机永不扫描种子二维码，见 [02 第 4 节](02-threat-model.md#4-秘密处理与生命周期)） | CameraX + zxing-cpp | 不需要 |
| `CardChannel` | `oms-signer-api` | `transmit(apdu: Vec<u8>) → Result<Vec<u8>>`；连接状态；超时设置；关闭 | `IsoDep` | `oms-pcsc`（`pcsc` crate） |

规则：

- 实现层不解析业务含义。`QrCodec` 不知道 PSBT 是什么，`CardChannel` 不知道 Satochip 是什么。
- 错误以 `oms-signer-api` / `oms-core` 定义的错误类型返回；平台异常在壳应用内转换。
- `CardChannel` 的一次连接对应"一次贴卡"；断连后由上层重新建立安全通道。
- `CardChannel::transmit` 每次只原样发送一条完整 APDU，不拆分、不自动重试。超过平台单条传输上限（Android 为 `IsoDep` 的 `maxTransceiveLength`）的命令在发送前以 `Transport` 拒绝，任何字节都不得到达卡片。
- `CardChannel::close` 可重复调用，重复调用不报错，也不再次触达平台连接。关闭后 `transmit` 与 `set_timeout` 返回 `NotConnected` 且不触达卡片，`is_connected` 返回 false。
- `CardChannel::set_timeout` 必须如实反映平台能力。平台没有可用的调用级超时配置时返回 `Transport`，不能用空操作返回成功；PC/SC 传输的在途时限由资源管理器与读卡器驱动决定，调用方没有可设置或可靠保证的 deadline。
- Android 将 `TagLostException` 映射为 `Disconnected`，其余 `transceive` 抛出的 `IOException`、worker 拒绝与 interrupted 等映射为 `Transport`；PC/SC 失败主要为 `Transport`。签名与续签把两类统一按可续签的掉卡中断处理，都保留已验签进度并允许重新贴卡。同一物理移卡可能因驱动时序落到不同分类，真机分布与半截 APDU 是否已在卡内执行未测；两者都不改变 core 逐条独立验签与导出条件。

## 3. 交易与钱包规范

本节定义 `oms-core` 的交易验证、确认数据结构、钱包策略与单签账户规则。产品整体能力见 [01](01-product-specification.md)，已验证范围见 [验收证据](development/testing/evidence.md#兼容性与验证范围)，自动化闭环命令见[测试与验收](development/testing.md)。

### 3.1 PSBT 验证规则

输入为 **PSBT v0**，覆盖 **P2PKH / BIP44、P2SH-P2WPKH / BIP49、P2WPKH / BIP84、BIP86 P2TR key-path 单签**及第 3.3 节列出的受限 ECDSA 多签。单签由 core 按类型构造 `pkh`、`sh(wpkh)`、`wpkh` 或无树 `tr` 输出描述符；存在完整描述符时用 `miniscript::Descriptor` 解析并派生地址。后端返回的签名经 core 独立验签（ECDSA 做 low-S 归一化）后合并回 PSBT；单签导出裁剪结果，多签保留原 PSBT 和已有签名（二维码格式见[二维码与数据交换](protocols/qr-codes.md)）。

以固定的 SeedSigner commit `e92c4ea60d36dec8a2dec978bac1100e3dbe5892`（来源与摘要见 [PSBT](../../test-vectors/psbt/README.md)和[二维码向量](../../test-vectors/qr/README.md)）的 `psbt_parser.py` 为行为基准：

- P2PKH 与传统 P2SH 多签必须有 `non_witness_utxo`；其余优先 `witness_utxo`，否则 `non_witness_utxo`。
- `non_witness_utxo` 存在时必须核对：其 txid 等于输入引用的前序交易，被引用输出的金额与锁定脚本与 `witness_utxo` 一致；任何不一致拒绝签名。
- **未核验输入金额与严格模式**：为兼容 Sparrow、BlueWallet、Nunchuk 等观察钱包在二维码导出时剥离隔离见证 `non_witness_utxo`，默认兼容模式允许仅带 `witness_utxo` 的隔离见证输入进入审核，但按以下规则区分手续费可信性：
  - 单输入交易、全部输入带 `non_witness_utxo` 的交易、本机待签输入总数仅为 1 条（`owned.len() == 1`）且全交易仅该条待签输入缺失 `non_witness_utxo`（其余所有外部或已签足输入均带完整 `non_witness_utxo`）的交易，以及全部本机待签输入均采用 `DEFAULT`/`ALL` 路径的 BIP86 Taproot 交易，输入金额均受密码学认证（`fee_verified = true`）。只要本机待签的非 Taproot 输入达到 2 条及以上且存在任意输入缺失 `non_witness_utxo`，一律不得标为 `fee_verified = true`。
  - 其余存在缺失 `non_witness_utxo` 的多输入交易，在默认兼容模式下标记 `fee_verified = false` 并附加 `Warning::UnverifiedInputAmounts`（`unverified_input_amounts`）；若启用「严格手续费核验」（`require_non_witness_utxo = true`），core 直接拒绝审核（`missing_full_prevtx`）。
- **同会话防同 `txid` 跨轮重签**：当前活跃会话内存（`SessionTxGuard`）中记录本会话已产生至少一条已验签名的交易公开摘要（`txid` 与各输入金额；保持与主流离线二维码签名器一致的无状态设计，不落盘、不跨进程重启：临时使用会话在离开前持续保留；已保存卡片钱包档案在每次签完或放弃返回钱包主页时销毁 `:session` 进程，故不跨次保留；多签跨设备独立会话亦不共享状态）。同会话内再次导入同一 `txid` 时：若声明输入金额与已记录不一致，拒绝审核（`conflicting_utxo_amounts`）；若当前或已记录交易存在未核验输入金额（`!fee_verified`），同样拒绝审核（`repeated_unverified_tx`）。审核阶段未签名即放弃，以及同一交易因掉卡中断在原流程内续签，均不受影响。
- 输入归属：存在完整钱包描述符时独立派生并比对公钥；PSBT 自报的派生路径只作为派生提示，不作为归属证据。无描述符多签的有限验证与风险提示见第 3.3 节。
- 找零：以当前钱包描述符的找零链（`/1/*`）独立派生比对；无法证明为找零的输出一律当作对外支付展示。
- 手续费 = 输入总额 − 输出总额；费率异常给出警告。
- **不对 Sparrow 正常导出的 PSBT 提出额外字段要求**；在此前提下，免费且有明确理由的检查（ECDSA 必须为 ALL、Taproot 仅 DEFAULT/ALL、网络一致、派生路径与账户一致、费率异常）可以比基准更严。
- 高风险或不支持的输入拒绝签名，给出明确原因。
- 混有其他输入：未匹配本机账户或钱包策略的输入不进入签名计划、不签名，审核页给出警告；无描述符时说明其钱包归属未验证。没有满足本机签名条件的输入时拒绝审核。
- 费用警告（只警告，不拒绝）：手续费超过非找零输出总额的 25%（SeedSigner `HIGH_FEES_WARNING_THRESHOLD`），或费率不低于 120 sat/vB（ShieldSigner 测试套件的固定阈值）。离线设备看不到内存池，所以费率阈值用固定值。
- 找零地址编号超过已证明归属输入的最大地址编号加 100 时，提示「找零地址 #<编号> 较靠后，恢复钱包时可能需要扩大扫描范围。」编号范围用于提示恢复风险。通过描述符核验的找零按找零展示，可按常规流程签名。

每条规则都要有正向与反向测试向量，放在 `test-vectors/`。

### 3.2 交易确认界面

确认页面展示的数据全部来自 core 的待审核交易结构（`TransactionReview` / FFI `ReviewSnapshot`），壳应用严禁自行相加金额或计算手续费占比。

| 字段 | 要求 |
| --- | --- |
| 交易总额汇总 | 由 core 统一输出只读汇总字段：对外付款合计 `total_payment_sat` / `total_payment_btc` / 千分位聪串 `total_payment_sat_formatted`；仅当 `fee_verified == true` 时输出已核验总支出 `total_spend_sat` / `total_spend_btc` / `total_spend_sat_formatted`（等于 `total_payment_sat + fee_sat`），以及总支出 `> 0` 时的定点手续费占比 `fee_percent`（如 `"0.06%"`）；当 `fee_verified == false` 时 `total_spend_*` 与 `fee_percent` 均为 `None`，界面只汇总已核验对外付款合计并单独以琥珀色警示标注未核验手续费，绝不将未核验手续费混入已核验总额 |
| 对外付款 | 逐个列出每个非找零输出：输出索引、完整地址（支持完整查看与逐字符核对）、脚本类型、金额（BTC 8 位小数与 core 提供的千分位聪格式串 `amount_sat_formatted`） |
| 找零 | 输出索引、找零链索引、钱包脚本类型、完整地址及逐字符核对入口、金额（BTC 8 位小数与 core 提供的千分位聪格式串 `amount_sat_formatted`），并标明「已由本钱包描述符验证」；无法证明为找零的输出按对外付款展示 |
| 手续费 | 绝对金额（`fee_sat` 与千分位 `fee_sat_formatted`）、费率（`fee_rate` sat/vB）；手续费或费率异常时，在已核验的警告中展示占比。当 `fee_verified == false` 时，总览卡内标示申报手续费、未核验费率和「请勿重复签名」，卡内可展开原因 |
| 交易属性 | 已核验时列出输入笔数及 `input_sat`（以 BTC 显示）；非零 `nLockTime` 在审核警示区显示；网络由导入前置核验和全局 Signet 横幅体现 |
| 警告与拒绝原因 | 基于 core 结果展示；无描述符时将未匹配输入说明为归属未验证，并持续显示有限验证风险 |

用户确认的是 core 冻结后的审核数据；签名计划由这份数据生成，任何变化都要求重新导入并审核（[02 第 7 节](02-threat-model.md#7-测试隔离与安全审查清单)）。页面布局、滚到底门禁、滑动确认与已签二维码展示规范见 [UI 设计规范](design/ui-guidelines.md#8-比特币与硬件卡交互)和[页面流程](design/page-flow.md#5-交易审核与签名)。

### 3.3 当前钱包

当前钱包是 core 核验输入归属、找零与收款地址的可信根。一次会话只使用一个当前钱包，网络默认主网（主网与 Signet 按网络隔离并在会话内冻结）。临时钱包只存在于该会话内存。

**收款地址核验范围**：地址全部由当前钱包描述符本地派生。页面按收款链与找零链分页列出地址（每页 10 个，索引 `0–199`）；扫码核验外部地址或 `bitcoin:` URI 时，core 仅在当前网络、当前账户的收款链与找零链索引 `0–199` 内查找：匹配时返回链、索引与完整派生路径；未匹配时说明已查范围并提示不要使用该地址，不声称“一定不属于本钱包”。

**公开钱包档案**

- `WalletProfile` 以独立 ID 标识，保存 1–32 字符的名称、创建时间、主网或 Signet、单签或多签、脚本类型、派生路径、8 位大写主指纹、标准账户 xpub／tpub，以及本机登记卡的完整身份公钥和卡型（本机已保存档案仅绑定硬件签名卡）。一张卡可关联多个档案。原生 P2WSH 档案可先保存已确认的本方账户，标记为待配置；补全后保存已确认、带校验和的完整双分支描述符。单签无该字段。
- 建档的公开账户从硬件卡实际读取并经用户确认。空白卡初始化仅在锁定卡片身份及完整账户读回核验成功后，才可用默认 P2WPKH 账户 0 建档。扫码建立多签档案时，只有网络、完整 origin 和 xpub 精确匹配的已确认账户可复用，否则须现场贴卡核对相应账户。多签配置由 core 校验并由用户确认完整策略。加载时 core 复核网络、脚本、路径、扩展公钥序列化及完整多签策略，本方 origin 和 xpub 恰好匹配一次。只读视图可派生地址、导出公开账户并预览 PSBT。PSBT 不能创建、修改或替换钱包档案。签名授权与续签仍须实时向后端读取完整账户并比对，含压缩公钥、链码、父指纹、派生路径及主指纹。
- `WalletProfileRegistry` 在主进程中串行执行原子更新并读回验证，支持默认关闭或可选开启「密码保护」的双模式硬件 Keystore 密钥策略（详见 [02 第 3.2 节](02-threat-model.md#32-手机上保存的公开钱包档案)）。异常库拒绝加载并提供清空重建恢复；开启或关闭「密码保护」本身均须通过一次系统认证，且开启前须设备已设置系统安全锁屏。
- 钱包色槽为 0–5，卡片为 0–2，两者分别按全库选择首个未占用槽，用尽后取新增前记录数对槽数的余数。色槽随记录持久化。旧钱包载荷以大端记录数（0–256）开头，新载荷以大端整数 -1、版本字节 1、记录数开头，每条记录末尾新增大端整数色槽；合法旧档按原始全库下标循环补槽，下次写回整表。信封认证、版本、范围、完整记录和 EOF 全部校验成功才可使用。
- 首页拖动只改临时顺序，松手时在钱包注册表写锁内重读全库，校验目标 ID 列表是所选网络的完整排列，仅替换该网络占据的位置。重锁、取消或写失败清除临时顺序，仅向发起操作的同一解锁会话发布成功结果。首页视图偏好写入 `onboarding`（`deck` 或 `list`，默认 `deck`），色槽和排序均在加密档案内。
- 首次补全只写入仍待配置的原档案，保留 ID、名称和色槽；用同一公钥再建多签钱包时分配独立档案 ID、名称及与来源档案不同的色槽，注册表在写锁内复核并拒绝同一账户与卡片的重复配置。
- 卡片详情按卡型与完整身份公钥在主进程查询所有网络的已保存钱包档案（`AssociatedWalletsLookup.Ready` / `Unavailable`）；真正删卡写入与 Binder `CARD_REGISTRY_WRITE` 共用 `WalletProfileRegistry` 写锁临界区原子守卫，仍有关联、档案锁住、读取失败或身份已变更时一律 fail-closed 拒绝删除。从卡片详情启动凭据管理或重置时经 `SessionHandoff` 携带 `HANDOFF_TARGETED`、`SELECTED_CARD_TARGET` 与 `CARD_ASSOCIATED_WALLETS` 交接至 `:session`；定向目标在子进程校验缺失或 Binder 读取失败时立即中止会话不降级，Satochip 定向重置在 `inspect` 前先做零 PIN `Authentikey` 核验。卡片工具的初始化与重置分别以 `SATOCHIP_INIT` / `KEYCARD_MANAGE` / `SATOCHIP_RESET` / `KEYCARD_RESET` 发起 `:session`（未记录硬件身份不进入跨进程）；`:session` 读库异常回落并支持 `openProfileId` 复查后打开；重置在发出命令后失焦／门禁失守退出时回传 `resetResultUnknown`。
- 从**卡片**档案发起签名时，通过 `WalletSession::open_card_profile(account, model, expected_identity)` 零贴卡、零 PIN 离线载入当前网络、账户、完整策略及绑定身份（设置 `profile_locked`，禁用改账户或修改多签策略），直接开放离线 PSBT 扫码与审核（`Transaction::confirm` 锁定计划进入 `SignState::Authorizing`，未验签前可调用 `Transaction::cancel_authorization` 清空计划及 PIN 返回 `Review`）；确认审核并输入当笔 PIN 后，由 `Transaction::sign_with_card` / `resume_with_card` 在同一次 `CardChannel` 连接内顺序执行：① 零 PIN 锁定身份握手验证 → ② 单次 `VERIFY_PIN` → ③ 实时卡能力与 5 项完整 `get_account` 账户比对 → ④ 按确认计划逐条签名与 core 独立验签。身份不匹配（`InvalidCardIdentity`）或卡报剩余重试次数（`SessionError::CardWrongPin { remaining }`、`CardPinRejected`）的处理见 [02 第 2.2 节](02-threat-model.md#22-交易授权与中断续签)；账户不符（`CardWalletMismatch`）时立即擦除 PIN、关闭通道并拒绝交易。

**建立与多签策略**

- 建档与「仅本次临时使用」在首次读取后由 core 用 `get_account` 读出账户路径的 xpub 与指纹；单签由此组成描述符，多签完整策略由用户确认公开配置建立（未记录卡首次风险提示见 [Keycard 第 4 节](protocols/keycard.md#4-android-添加钱包与交易授权)和 [Satochip 第 3 节](protocols/satochip.md#3-安全通道与身份确认)）。
- **钱包策略来源约束**：本设备账户只能从后端读取；允许导入受限的多签公开配置，经本设备账户匹配及用户确认后建立会话钱包；PSBT 不能自行建立或替换钱包策略。多签配置中的本设备账户必须与 `get_account` 返回的实际账户公钥、链码与路径一致，不能仅匹配主密钥指纹。临时配置只保留在当前会话内存。
- 多签配置文本不超过 2,048 ASCII 字节，接受以下三类公开输入之一：
  1. 原始 ASCII 输出描述符：一条带校验和的 `/<0;1>/*` 描述符，或依次排列、分别带校验和且策略完全一致的 `/0/*` 和 `/1/*` 描述符（支持经 `ur:bytes` 动态分片封装）；
  2. BIP129（BSMS 1.0）文本配置（可单帧或经 `ur:bytes` 分片封装）：严格 4 行结构，第 1 行必须为 `BSMS 1.0`；第 2 行为下文约束的 `sortedmulti` 描述符模板（支持 `/**` 或 `/<0;1>/*`，允许省略 `#checksum`）；第 3 行为 `/0/*,/1/*` 或 `No path restrictions`（拒绝其他自定义路径限制）；第 4 行为钱包首地址，core 独立按本配置派生收款索引 `0` 的地址必须与第 4 行逐字符一致；
  3. 结构化 `ur:crypto-output`（BCR-2020-010）：由 `oms-core` 内置受限 CBOR 解码器按白名单标签与深度上限直接解析并转换为同一内部策略模型。
- 仅接受 `sh(sortedmulti(...))`（`m/45h`）、`sh(wsh(sortedmulti(...)))`（`m/48h/coinh/accounth/1h`）、`wsh(sortedmulti(...))`（末位 `2h`）。各签名者采用同一网络及所选账户路径，2 至 5 名、门限 1 至人数。每个签名者须为不同的公开扩展密钥，本设备恰好匹配一次。拒绝未排序的 `multi(...)`、Taproot 多签与 Miniscript。Legacy 不使用账户编号层。
- 已确认配置的多签签名计划绑定描述符与本机账户。完整脚本按各索引做 BIP67 排序后独立派生；传统 P2SH 要求完整前序交易，SegWit 使用 BIP143，三种封装仅允许 SIGHASH_ALL。签名计划只纳入未最终化、已有有效签名低于门限且本方尚未签名的归属输入。已证明归属的最终化输入拒绝；无法证明归属的输入保留并按外部输入展示。相关已有签名须为可由策略公钥验证的 low-S SIGHASH_ALL。回传保留原 PSBT 的元数据和已有签名。已确认配置的结果页分别显示本机新签名进度与达到门限的输入数，未核验的输入不计入。
- Android 多签入口只提供 BIP48 原生 P2WSH。未导入描述符时，每次进入交易扫描前须明确确认风险；core 核对本机派生公钥是否包含在与 UTXO 匹配的标准排序多签脚本中，并执行适用的 UTXO、金额、签名条件及已有签名检查，所有输出按对外付款展示（可给出「疑似找零 · 未验证」提示，不改变付款分类、金额及手续费计算）。地址派生仍须先确认描述符，导入后不提供无描述符回退。
- 卡片账户切换进行中取消时先撤销授权并等待在途操作结束，再对照原账户与实际钱包；若账户已变或无法核对，清理并结束会话、提示重新打开；未改变才返回账户设置。等待期间不接受新操作，前台条件失守仍立即开始会话清理。

**会话使用与清理**

- 存在完整描述符时，PSBT 没有任何输入能由当前钱包独立证明归属则拒绝审核；无描述符时没有满足本机签名条件的输入则拒绝（第 3.1 节）。
- 每次签名授权与续签时，core 先用 `get_account` 读取后端完整账户并比对 5 个字段，不一致即拒绝签名。到达 `Export`、`Rejected`、`Closed`、取消或导入下一笔交易时立即确定性擦除 Rust 侧 PIN；仅已登记卡片在 PIN 验证通过后的账户复核或签名阶段遇到通信中断时，FFI 才报告可续签中断（`SignState::Interrupted`）并按 `tx_revision` 短时保留恢复 PIN（详见 [02 第 2.2 节](02-threat-model.md#22-交易授权与中断续签)）。
- 临时钱包与已保存档案的退出和清理条件见 [02 第 4 节](02-threat-model.md#4-秘密处理与生命周期)及[页面流程](design/page-flow.md#钱包主页与返回)。

每条规则都要有正向与反向测试，用 `oms-signer-seed-testing` 的 `TestSeedSigner` 在 `oms-core` 中验证。

### 3.4 单签账户类型

账户身份包含网络、脚本类型与账户编号。内部初始账户为 P2WPKH；P2PKH、P2SH-P2WPKH、P2WPKH、P2TR 分别使用 BIP44/49/84/86 的 `m/purposeh/coinh/accounth`，仅收款 `/0/index` 与找零 `/1/index`。Satochip 0.16 与 Keycard 支持四类（`oms-signer-seed-testing` 测试实现同样覆盖四类），0.12 仅前三类，能力由 Rust 后端提供。Keycard BIP86 Schnorr 合同见 [Keycard 第 8 节](protocols/keycard.md#8-keycard-bip86-schnorr-签名)。切换类型或编号必须重读后端并撤销旧审核、签名计划与迟到结果；网络保持会话冻结。

P2PKH 必须有完整 `non_witness_utxo`，核对 txid/vout，并与同时存在的 `witness_utxo` 一致。嵌套隔离见证必须核对 `redeemScript` 为独立派生的 P2WPKH 程序及外层哈希。ECDSA 仅 ALL。BIP86 仅无脚本树的 key-path，支持 DEFAULT/ALL，拒绝脚本路径、annex、其他 sighash；核对内部公钥、core 独立计算的输出公钥及全部输入 UTXO。PSBT 仍为 v0，Schnorr 写入 `tap_key_sig`，导出保留已验证签名。

签名项中的 `expected_public_key` 始终是派生的压缩公钥；BIP86 上下文另携带 core 独立计算的输出 x-only 公钥，并明确要求无树 TapTweak。后端只能执行或拒绝，core 用输出公钥独立验签后才计进度。Satochip 0.16 的同次贴卡要求、指令顺序和策略拒绝条件见[账户读取与签名](protocols/satochip.md#4-账户读取与签名)。

账户导出含脚本类型、完整 origin、深度、父指纹及标准 xpub/tpub（不做 SLIP-132 前缀转换）。导入观察钱包时须核对账户类型。编码见[二维码与数据交换](protocols/qr-codes.md)，切换方式见[页面流程](design/page-flow.md#3-账户导出与多签配置)。

## 4. 参考

1. [BIP174 PSBT](https://github.com/bitcoin/bips/blob/master/bip-0174.mediawiki) / [BIP143](https://github.com/bitcoin/bips/blob/master/bip-0143.mediawiki) / [BIP32](https://github.com/bitcoin/bips/blob/master/bip-0032.mediawiki) / [BIP39](https://github.com/bitcoin/bips/blob/master/bip-0039.mediawiki) / [BIP84](https://github.com/bitcoin/bips/blob/master/bip-0084.mediawiki)
2. [Bitcoin Core：PSBT 使用说明](https://github.com/bitcoin/bitcoin/blob/master/doc/psbt.md) / [输出描述符说明](https://github.com/bitcoin/bitcoin/blob/master/doc/descriptors.md)
