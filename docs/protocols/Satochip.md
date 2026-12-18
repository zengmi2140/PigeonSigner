# Pigeon Signer：Satochip 协议

> **读者**：实现和审查 Satochip 卡片后端、FFI 与真卡测试的开发者、Agent 和审计方。

签名计划、账户匹配和跨卡族接口遵循 [04 公共契约](../04-接口与规范.md)。安全边界见 [02](../02-威胁模型与安全边界.md)，已测组合见 [06](../06-当前状态与待办.md)。

规范覆盖 0.12 / 0.5 与 0.16 / 0.1。第 1–7 节的旧版线格式与五轮重置描述适用于 0.12；0.16 及双版本共同约束以第 8–9 节为准。实现与验收状态见 06，规范批准不表示产品已支持。

协议层用 Rust 实现，便于跨平台复用并逐条检查响应状态字（SW），避免在 Android 引入 Java SDK 的 bitcoinj 与 BouncyCastle 传递依赖。

## 1. 命令范围

签名会话只使用以下命令；卡片初始化另需的命令见第 6 节，跨卡族 PIN 修改与 Keycard PUK 解锁见[04 第 5.3 节](../04-接口与规范.md#53-跨卡族-pin-修改与-keycard-puk-解锁)。不实现重置种子、2FA 与卡标签设置（需要时用外部工具）：

**版本识别**：协议版本由卡自己的响应形状决定，不需要用户选择。SELECT（Satochip AID）在 0.16 / Applet 0.1 直接返回 18 字节应用信息；0.12 / Applet 0.5 返回空数据，需要再发 GET STATUS 取 12 字节状态。`oms-ffi` 的 `CrossFamilyCardProbe` 与 `identify_card_for_management` 统一完成跨卡族识别（签名首贴由 `CrossFamilyCardProbe` 在同一连接内先试 Satochip、无匹配则回落 Keycard 4.0，并对已有钱包的卡无 PIN 发起 `INIT_SECURE_CHANNEL` / v2 握手完成身份匹配或提取）：不发 PIN、不打开未授权的签名通道、不写卡，调用结束即关闭通道。识别结果只用于选择后续协议规则集，不单独认证卡身份；真正授权时后端仍按 `select` 复检协议与 Applet，不符在发送 PIN 前返回 `ProfileMismatch`（第 2 节）。识别失败（无兼容 Applet、协议或 Applet 不受支持、NFC 不可用、通道中断）不自动重试，壳应用可让用户重新贴卡或手动选择版本；手动选择的版本同样会在探针或授权时复检。识别读取的字段与 GET STATUS 一样未受通道认证保护，只能作提示或拒绝依据。初始化与恢复出厂不在入口单独识别：两者的会话自己在第一次只读贴卡里确定版本（初始化用 `inspect_initialization_card_auto`，恢复出厂用 `CardResetSession::new_auto()`），识别后按该版本复检并锁定会话，入口不额外增加贴卡。

| 命令 | 用途 | 在安全通道内 |
| --- | --- | --- |
| SELECT（Satochip AID） | 选中 Applet | 否 |
| GET_STATUS | 协议版本、是否已初始化、PIN 剩余次数、2FA 标志 | 否 |
| INIT_SECURE_CHANNEL | 建立加密通道 | 否 |
| PROCESS_SECURE_CHANNEL | 信封：后续命令加密后装入 | 是 |
| VERIFY_PIN | 验 PIN | 是 |
| BIP32_GET_AUTHENTIKEY | 取卡身份公钥，用于验证卡回复的签名 | 是 |
| BIP32_GET_EXTENDED_KEY | 按路径派生 xpub / 公钥 | 是 |
| SIGN_TRANSACTION_HASH | 对 32 字节哈希 ECDSA 签名 | 是 |

`BIP32_GET_AUTHENTIKEY` 的响应只含 `x_coordinate_length(2)=32 || x_coordinate(32) || signature_length(2) || self_signature(DER)`，不返回完整 SEC1 公钥。客户端验证签名并从 32 字节 X 坐标恢复压缩 Authentikey；不得把该响应解析为 64 字节未压缩点。

## 2. 安全通道结构

细节以卡片对应版本的 SatochipApplet 与 pysatochip `SecureChannel.py` 源码为准，不凭记忆实现。卡片协议 `0.12` / Applet `0.5` 的流程是：手机生成 secp256k1 临时密钥对发给卡；卡用身份密钥做 ECDH 并返回身份公钥与握手签名；双方从共享点推导 AES 密钥与 MAC 密钥。客户端发出的 PROCESS_SECURE_CHANNEL 请求包含随机 IV、长度、AES-CBC 密文与 HMAC-SHA1；卡校验请求 MAC。**该版本的卡片响应只有随机 IV、密文长度与 AES-CBC 密文，没有响应 MAC**，因此加密响应只提供机密性，不提供传输完整性或来源认证。没有配对或出厂证书链；握手身份只能由公钥自签名证明持有相应私钥，不能证明制造商身份。匹配源码、摘要与字段级向量见 [`test-vectors/satochip/`](../../test-vectors/satochip/README.md)。

卡身份探测与签名授权顺序见 `02` 第 5 节，本节规定协议命令顺序。签名会话首贴（`SatochipIdentityProbe`）在同一连接内先做版本识别并发送 `INIT_SECURE_CHANNEL`（不发 PIN），用本机统一登记库里同卡型的全部候选 `Authentikey` 验证握手签名（`0.16` 同时无 PIN 恢复自报 `Authentikey`）：命中已登记卡时直接锁定该公钥并进入二贴输入 PIN（走 `authorize_locked`，在发 PIN 前先用锁定公钥验新握手）；未命中且为 `0.16` 时经用户核对指纹或导入备份锁定公钥，同样走二贴 `authorize_locked` 零裸奔 PIN；仅当登记库未命中且为 `0.12` 时，由于 `0.12` Applet 要求先发送 `VERIFY_PIN`（INS `0x42`，成功响应只有外层 `0x9000`、无数据）后才允许调用 `BIP32_GET_AUTHENTIKEY`（INS `0x73`），因此经用户明确确认首次风险后允许一次先发 PIN 的兜底通道（PIN 通过前只允许 `VERIFY_PIN`，之后只允许一次 `0x73` 并补验握手签名；通过后可由用户手动确认记入登记库）。同一会话的后续通道全部先用锁定 Authentikey 验证握手签名再发送 PIN（未入库临时使用不保留会话 PIN）。卡片 Authentikey 与 BIP32 主密钥指纹是不同值；core 在账户读取后另行将主密钥指纹与当前钱包比对，不能用它代替卡身份锁定。

此边界已由负责人授权按真实协议更新。实现不得把无 MAC 响应称为已认证；必须验证握手签名、Applet 明确提供的 Authentikey 签名和派生子公钥自签名，严格检查响应长度、填充、数据结构与外层 SW。无法验证或格式不符时统一拒绝并结束通道，不重试、不向调用方区分解密填充细节。GET STATUS 与外层 SW 未受通道响应认证保护，只能作为提示或拒绝依据，不能单独证明卡状态、PIN 授权或签名成功。所有返回签名仍由 `oms-core` 按预期公钥独立验签后才会写入 PSBT。密码学原语来自 `secp256k1`（ECDH）与 RustCrypto（`aes`、`cbc`、`hmac`、`sha1` / `sha2`）；SHA-1 仅为旧协议互通，不用于交易摘要或签名安全性判断。

## 3. 参照实现

同一协议的四份实现，互相印证；任何细节不确定时同时看两份：

| 项目 | 语言 | 用途 |
| --- | --- | --- |
| [SatochipApplet](https://github.com/Toporin/SatochipApplet) | Java Card | 卡那一侧的真相：命令字节布局、SW 错误码、通道推导方式 |
| [pysatochip](https://github.com/Toporin/pysatochip) | Python | 最易读；`SecureChannel.py` 是整个通道，`CardConnector.py` 一命令一函数；ShieldSigner 与 Electrum 插件在用。翻成 Rust 的首选"伪代码"；同时是桌面裁判 |
| [Satochip-Java](https://github.com/Toporin/Satochip-Java) | Java | NFC 场景下超时与重连处理的参考 |
| [SatochipSwift](https://github.com/Toporin/SatochipSwift) | Swift | iOS CoreNFC 接法的参考 |

## 4. 协议实现注意事项

以下限制按固定协议与向量核对：

1. **公钥恢复的历史包袱**：与测试卡匹配的协议 `0.12` / Applet `0.5` 在 BIP32_GET_EXTENDED_KEY 中返回链码、子公钥 x 坐标、子公钥自签名与 Authentikey 签名，不直接返回完整公钥。客户端必须验证两个签名，并从有效自签名恢复压缩公钥的奇偶位；不能把未验证的 x 坐标当作公钥。较新格式仅在其来源与正反向向量被固定后才可接受；未知版本或响应形状一律拒绝。
2. **派生缓存**：0.12 卡缓存已派生路径；测性能必须用不同路径。0.16 每次连接内重新派生，派生与签名须在同次贴卡内完成。
3. **PIN 会话丢失**：断连或超时后命令返回"未授权"类 SW。同一通道内不自动重验 PIN，映射到契约的"需要重新授权"，走状态机的"已中断 → 授权"回边。重新授权是新的贴卡与新通道，是否需要用户重输 PIN 按 `02` 第 2.2 节的会话 PIN 规则。
4. **每次重新贴卡都要重建安全通道**：会话密钥与 IV 不跨贴卡复用；"一次贴卡"就是一个传输会话。
5. **NFC 供电**：连续派生加签名可能触发 `TagLostException`；需按实测手机与卡片组合验证；软件接入与 USB 自动回归不能证明射频可靠性。

## 5. 实现规则

- `oms-signer-satochip` 只依赖 `CardChannel` trait。桌面上由 `oms-pcsc` 实现，显式忽略测试与 `oms-cli` 对真卡调试；Android 由 `IsoDep` 实现，未来 iOS 需提供对应适配。桌面测试不能替代手机端生命周期、NFC 与光学验收。
- 每个响应检查 `SW == 0x9000`；其他 SW 映射为 `oms-signer-api` 的错误并中止当前输入。不吞、不重试。
- 上述 SW 与 PROCESS_SECURE_CHANNEL 响应本身没有响应 MAC，故通过 SW 检查不等于响应已认证。PIN 失败、账户派生与签名命令均须以卡片后续实际响应及签名验证结果决定；外层状态只能触发拒绝，不能替代验证。具体按响应类型收敛如下：
  - `0x73`/`0xAD`/`0x6C`（Authentikey）、`0x6D`（含 `chain_code` 与公钥）、`0x7C`（Schnorr tweak）及 `0x7A`/`0x7B`（ECDSA / Schnorr 签名）与 `0x98`（初始化与 `0xAD`/`0x73` 交叉核对）：即便攻击者保持 `IV[12..16]` 计数器合法并翻转 `IV[0..12]` 通过 AES-128-CBC 解密与 PKCS#7 填充检查，仍由内嵌卡签名、预期身份 / xpub 交叉比对及 `oms-core` 独立验签拦截并关闭会话。
  - `0x30`（0.16 `GET_RANDOM`）：没有响应 MAC 或内嵌签名，篡改 `IV[0..12]` 可在解密通过后静默改写解出的卡随机数；完整性不靠密文层提供，而靠手机 CSPRNG 经 SHA-256 混熵兜底（[04 第 5.2 节](../04-接口与规范.md#52-熵混合与生成入口)）。`0x9A`（0.12 `CHALLENGE_RESPONSE_PKI`）：虽无响应 MAC，但响应附带 `Authentikey` 对 `"Challenge:" || random32 || host_challenge` 的 ECDSA-SHA256 签名，结合每次新生成的主机挑战与会话锁定 `Authentikey` 验签防重放与篡改。
  - `SELECT`/`GET_STATUS`、恢复出厂（`0.12` `0xFF` 与 `0.16` `0xFD AA 55` 及空白态核验）与 `VERIFY_PIN`/`SETUP` 的 `SW`：无响应认证，仅作失败关闭（fail-closed）与禁止静默降级，不构成状态真实性或来源证明。
  - 任一信封、计数器、解密或验签错误当场关闭通道、零化会话密钥且不自动重试；`InvalidEnvelope`、`Counter`、`Decryption` 均统一收敛为 `InvalidResponse`（签名边界见 `SignerError::Internal`），初始化非通信错误同步擦除缓存 PIN，不暴露填充或解密细分 Oracle 差异。
- 安全边界与 PIN 生命周期见 `02-威胁模型与安全边界.md` 第 2.2 节。

## 6. 卡片初始化

把未初始化的卡写成可签名的钱包。两条入口共用写卡流程：从已有备份初始化（12 词或 24 词，种子输入同[04 第 3 节](../04-接口与规范.md#3-当前支持范围)第 9、10 条），或由 `oms-card-provisioning` 结合卡内随机数生成新助记词（统一固定 24 词）。随机数来源、备份校验、PIN 与卡身份的安全规则见 [02 第 5.1 节](../02-威胁模型与安全边界.md#51-卡片初始化)和 [02 第 9 节](../02-威胁模型与安全边界.md#9-已知边界与已接受权衡)。本节规定命令与顺序。字节布局、前置状态与 SW 以 Applet 固定 commit 的源码与 `test-vectors/satochip/` 向量为准。

| 命令 | INS | 用途 |
| --- | --- | --- |
| SETUP | `0x2A` | 以出厂默认 PIN 授权，写入用户 PIN0、手机随机生成的 PUK0 与 PIN1 / PUK1，以及内存与 ACL 参数 |
| EXPORT_PKI_PUBKEY | `0x98` | 读取 65 字节未压缩 Authentikey（需 PIN） |
| EXPORT_AUTHENTIKEY | `0xAD` | 未写种子时读取 Authentikey（需 PIN） |
| CHALLENGE_RESPONSE_PKI | `0x9A` | `0.12` 初始化生成新助记词时传入 32 字节主机挑战，读取卡内 `ALG_SECURE_RANDOM` 生成的 32 字节随机数及 `Authentikey` 签名（需已 setup、需 PIN） |
| BIP32_IMPORT_SEED | `0x6C` | 写入 64 字节 BIP39 种子（passphrase 已并入；需 PIN；已有种子时返回 `0x9C17`） |

上述命令都在安全通道内发送。初始化流程本身不发送个人化命令（`0x92`、`0x94`、`0x99`）、出厂证书命令（`0x93`）、重置种子、2FA 与卡标签命令；修改 PIN 由[04 第 5.3 节](../04-接口与规范.md#53-跨卡族-pin-修改与-keycard-puk-解锁)的独立 `CardCredentialSession` 流程承接。

初始化设置阶段结束并取得卡片 `Authentikey` 后，锁死本会话身份、在当前前台会话内保留 PIN 并关闭通道；Satochip `0.12` 与 `0.16` 均自动分配默认卡名（`Satochip #N`）静默保存入本机「我的卡片」（不弹窗、不要求系统锁屏验证），并直接流转至「写入密钥」（选择「创建新的助记词」或「导入已有助记词」），不插入「准备备份」过渡页。内部命令顺序如下：

1. SELECT、GET_STATUS：按卡型核验协议版本与状态（`0.12` / Applet `0.5` 为 12 字节，`0.16` / Applet `0.1` 为 18 字节），要求安全通道且未启用 2FA。已有种子的卡拒绝写入，不提供覆盖或重置。GET_STATUS 未经认证（第 2 节），只用于选择分支；它决定第 3 步的 PIN 页面，因此壳应用先贴卡识别，再让用户输入 PIN。
2. 建立安全通道：若已锁定预期 `Authentikey`（或同会话后续取熵／写卡已锁定身份），在发送 PIN／SETUP 前直接验证握手签名；仅无预期身份的未知 `0.12` 首贴暂存握手签名待第 4 步补验。
3. 未 setup 的卡：用户设置新 PIN，发送 SETUP。已 setup、未写种子的卡：用户输入该卡已有的 PIN；不得把为新卡设置的 PIN 当作已有 PIN 发送。之后 VERIFY_PIN。
4. 卡身份：读取 `0x98` 与 `0xAD`，二者与预期 `Authentikey`（若有）及本通道握手签名者须是同一把密钥；任一项不满足即结束，不写种子。通过后锁定该 Authentikey、自动以默认卡名静默记入本机「我的卡片」并保留本次前台会话 PIN。
5. 取卡内随机数与写卡：在「写入密钥」选择「创建新的助记词」时另行贴回同一张卡，用锁定身份验握手并自动发送会话 PIN 后取 32 字节卡内随机数（`0.12` 用 `0x9A` 并用锁定 `Authentikey` 验签，`0.16` 用 `0x30`），与手机随机数混熵生成 24 词（失败经用户显式确认可仅用手机随机数生成 24 词）；写卡时在确认风险后贴回同一张卡，先验握手与自动发送会话 PIN 后发送 `IMPORT_SEED`。写卡阶段拒绝未 setup 的卡，不得发送 SETUP。
6. 读回：按所选并冻结的会话网络，主网取 `m/84h/0h/0h`，Signet 取 `m/84h/1h/0h`。卡内派生该账户路径及其 `/0/0` 子公钥（BIP32_GET_EXTENDED_KEY），与 `oms-card-provisioning` 从种子独立派生的账户 xpub（含链码）及子公钥逐字节比对；主密钥指纹只作展示。一致才算初始化成功。
7. 完成与交接：读回核对一致后，按 02 第 4 节清理秘密、关闭通道并退出承载秘密的进程；主进程确认退出与门禁后展示完成页，用户点「返回首页」后可从「添加钱包」选择账户并保存公开钱包。初始化不生成待保存钱包档案。

中断处理（写卡不是原子操作；固定 Applet 的 SETUP 先改写个人化标志与 PIN 等持久字段，最后才置 setup 标志，未 setup 时 GET_STATUS 的 PIN 次数一律为 0）：

- SETUP 发出前掉卡：重新贴卡，从第 1 步开始。
- SETUP 已发出但未收到响应：不自动重发，不轮试默认 PIN 与用户 PIN。重新贴卡后，GET_STATUS 显示已 setup 时，按"已 setup、未写种子"处理，使用本会话设置的 PIN；显示未 setup 时，视为可能已部分写入，停止并提示用外部工具诊断，App 不提供重发。
- IMPORT_SEED 已发出但因通信中断未收到响应：结果未知，仅在当前前台会话保留待写种子。重贴时用锁定的 Authentikey 验证握手，再 VERIFY_PIN。卡片报告为空才允许本次重贴续写；卡片报告已有种子则按第 6 步只读核对，不符即停止。取消、失去前台或熄屏清理待写种子并结束会话，结果未知时提示保留备份。普通失焦后仅在主进程内存接续目标卡公开身份及写入前独立派生的预期账户，重新输入 PIN 后贴回原卡只读核对。缺少依据时提示无法核实。
- IMPORT_SEED 成功响应经解析并核对锁定的 Authentikey 后立即擦除手机上的种子，再核对公开账户。此后通信中断只允许重贴同一张卡只读核对。若卡片报告为空，停止并提示保留备份。
- PIN 被拒绝：不自动重试，显示卡报告的剩余次数。
- 格式错误、签名错误、身份不一致或非预期 SW 一律结束通道（第 5 节）。
- 取消或会话结束只结束手机会话，不撤销卡上已执行的命令。

接口边界：初始化是独立于 `Signer` 的流程，不修改 `Signer` 契约、签名会话的状态检查与 `oms-core`。`oms-signer-satochip` 只接收 64 字节种子、用户 PIN 与预期账户的公开信息，不依赖 `bip39`；`oms-card-provisioning` 不对外提供通用的种子导出；两者由 `oms-ffi` 的初始化会话组装，壳应用只得到词序号、进度与公开结果。同一时刻最多一条卡片命令在途；重复点击与重复贴卡回调不得并发发送写入命令；取消后的迟到响应一律丢弃，不推进旧会话，也不影响新会话。

版本不需要在入口单独识别：初始化会话从第一次只读 `inspect` 贴卡开始，`inspect_initialization_card_auto` 按响应形状返回 `CardInitInspection { model, state }`，壳应用用其中的卡型选择 PIN 页面与后续文案，并用它创建 `CardSetupSession::new_for_model` 或 `CardInitSession::new_for_model`。同一会话后续的识别改用 `inspect_initialization_card_for_model`，卡型与首次不同即拒绝（`VersionMismatch`），不静默改用新版本。识别只读：不发 PIN、不开安全通道、不写卡，通道在返回前关闭。识别失败时停在初始化页提示原因，可重新贴卡，不影响已进行的秘密会话；初始化入口不提供手动版本页，需要时先返回卡片动作页重新开始。会话在定档前结束（取消或中断）时，入口回到卡片动作页并把版本视为未知，下一次动作重新识别，卡片动作菜单本身不需要版本。
## 7. 卡片恢复出厂（0.12）

独立于初始化和 `Signer`。精确支持协议 0.12 / Applet 0.5、未开启 2FA、要求安全通道的配置；识别为 SELECT + GET_STATUS，允许已有种子或 PIN 锁定的卡，已空白卡无需重置。目标与前台边界见 `02` 第 5.2 节。自动定档的 Satochip 会话在第一次 `inspect` 贴卡里先用只读识别确定版本（第 1 节），再按版本继续；`CardResetProgress.model` 在识别前为空，`total_steps` 为 0，壳应用据此延后显示轮次。

1. 只读识别并关闭通道；用户确认备份与不可逆清除后等待移卡。
2. 连续五次重新供电，每轮只允许 SELECT 与明文 RESET_TO_FACTORY（`B0 FF 00 00`），不经安全通道。GET_STATUS、握手、PIN 等其他命令会打断计数，重置轮次中禁止插入。
3. 只接受空数据及依次 `FF04`、`FF03`、`FF02`、`FF01`、`FF00`；其他状态、额外数据、截断、跳步或倒退立即停止。这是本流程对第 5 节 `9000` 要求的局部例外，签名和初始化规则不变。
4. 每轮关闭通道并等待平台移卡通知，再由用户主动继续。最终 `FF00` 只进入待核实，另起贴卡执行 SELECT + GET_STATUS，要求 setup=false、seeded=false、2FA=false，否则不能显示完成。
5. 发送重置命令前记录可能已修改；超时、掉卡或取消不自动重发。结果未知只能只读检查；即使仍已设置也不自动续擦，重试须重新识别及确认。Android 普通失焦用 `CardResetSession.interrupt` 撤销本次擦卡授权并关闭 NFC，待在途工作收尾后读取结果。命令可能已发送时，原会话对象仅用于同一目标的只读核对。页面与重新确认规则见 [02 第 5.2 节](../02-威胁模型与安全边界.md#52-卡片恢复出厂)。
6. 同时最多一个操作；取消可关闭在途通道，迟到结果丢弃，进度仅在内存。Rust 负责协议与轮数，FFI 检查目标标签及确认，Android 负责移卡与页面；不新增依赖，不修改 core、Signer 契约。

## 8. 双版本协议差异

| 项目 | 0.12 / 0.5（现状） | 0.16 / 0.1 | 处理 |
| --- | --- | --- | --- |
| SELECT 响应 | 只有 `9000` | 返回与 GET_STATUS 相同的 18 字节状态 | 以 SELECT 响应形状和版本字段选择档案 |
| GET_STATUS | 12 字节 | 18 字节：`[0..4]` 版本；`[4..8]` PIN0、PUK0 剩余次数，`[6]`、`[7]` 固定 0；`[8]` 2FA；`[9]` 已写种子；`[10]` 已 setup；`[11]` 需安全通道（恒为 1）；`[12]` NFC 策略；`[13..18]` Schnorr / Nostr / Liquid / MuSig2 / 随机数策略（0 启用、1 禁用、2 封锁） | 按档案精确校验长度和取值 |
| INIT_SECURE_CHANNEL 响应 | `[x \| 自签名 \| authentikey 签名]` | 末尾追加 `[coordx_size(2) \| authentikey_coordx(32)]` | 0.16 解析尾部，并以该坐标无歧义恢复 Authentikey |
| 新建安全通道 | PIN 状态保留到 deselect | 注销 PIN 并关闭旧通道 | 现有流程每次都在新通道内验 PIN，加回归测试 |
| 卡片响应 MAC | 无 | **仍无** | `02` 的通道完整性限制原样适用于 0.16 |
| 无数据响应 | 外层 `9000`，不加密 | 相同：处理函数返回 0 字节时不经 `wrap()`，只有外层 `9000` | VERIFY_PIN、SETUP、`0xFD` 的成功响应都没有加密信封 |
| 派生密钥 | 卡内缓存 | 只存在于本次连接；断开后用 `P1=0xFF` 签名返回 `0x9C13` | `sign_item` 已逐条先派生，补断开后续签测试 |
| SignTransactionHash | 签名 | 明确不保证低 S | 已执行 `normalize_s` 后验签，补高 S 向量 |
| SETUP | 默认 PIN 与 pin1 / ublk1 字段生效 | 默认 PIN 与 pin1 / ublk1 被忽略；PIN、PUK 重试次数须在 1–16 之间；只读到 PUK 为止 | 继续发送现有载荷（5 / 1 次），向量固定 0.16 行为 |
| VERIFY_PIN | P1 为 PIN 编号 | P1 必须为 `0x00` | 确认并加测试 |
| `0x73` / `0xAD` / `0x98` | 需要 PIN | 不需要 PIN；未写种子时 `0x73` 返回 `0x9C14` | 0.16 身份读取改用 `0xAD`，与握手恢复的 Authentikey 交叉核对 |
| 导入种子 | 0–64 字节 | 16–64 字节 | 64 字节，无影响 |
| 恢复出厂 | 明文 `B0 FF 00 00` 连续五轮供电 | 安全通道内一条 `B0 FD AA 55`，不需要 PIN，清除顺序防中途断电；明文 `0xFF` 被拒绝 | 新增 0.16 状态机 |
| GET_RANDOM / 卡内熵 | 无 `0x30`，改用安全信道内 `INS_CHALLENGE_RESPONSE_PKI (0x9A)`（传 32 字节主机挑战，返回 `random32 | sig_len(2) | DER_sig`，需已 setup 与 PIN0）并用锁定 `Authentikey` 验签 | INS `0x30`，P1 为 1–64 字节，本项目发送 P2=0；需已 setup、已验 PIN、随机数策略为启用；功能关闭或封锁均返回 `0x9C4A`，未授权返回 `0x9C06` | `0.12` 与 `0.16` 统一每次显式生成时新贴卡读取 32 字节 |
| NFC 策略 | 无 | 禁用或封锁时，Applet 的非接触 `select()` 均抛出 `0x9C48` | 映射为明确错误，提示用读卡器处理；不从该 SW 区分关闭或封锁 |
| NDEF Applet | 无 | 卡上另有 NDEF 应用，系统读卡时可能打开 satochip.io | App 前台使用 reader mode 加 `FLAG_READER_SKIP_NDEF_CHECK`，不受影响；在使用说明中写明 App 外贴卡可能弹出浏览器 |
| 已移除命令 | — | `0x6F`、`0x71`、`0x6E`、`0x40`、`0x48`、`0x74`、`0x75` 返回 `0x9C26` | 本项目不使用，加负向向量防误用 |

状态码须按命令上下文解释：`0x9C4B` 来自修改已封锁功能的 `setFeaturePolicy()`，`0x9C49` 来自修改已封锁 NFC 的 `setNfcPolicy()`；本项目不发送这两个策略修改命令。关闭与封锁的细分只来自状态字段，不能从 `GET_RANDOM` 或 SELECT 的上述 SW 推断；状态字段本身仍未经认证。`GET_RANDOM` 的 P2=0 是请求编码约定，固定版本处理函数并不校验 P2。

0.16 固定版本还提供 `Musig2GenerateNonce (0x7E)` 与 `Musig2SignHash (0x7F)`。BIP327 基础方案要求全部参与签名者协作，即 n-of-n，不能据此声称支持任意 2-of-3 阈值签名；本项目当前不使用这两个命令，也不把它们纳入多签能力。

依据：[固定版本 Satochip.java](https://github.com/Toporin/SatochipApplet/blob/048d789af6581d0391a1581358f28db0c4915230/src/main/java/org/satochip/applet/Satochip.java) 的 `process()`、`select()`、`setup()`、`resetToFactory()`、`GetStatus()`、`getRandom()`、`setFeaturePolicy()`、`setNfcPolicy()`，`SecureChannel.java` 的 `initiate()`、`unwrap()`、`wrap()`，以及 `CHANGELOG.md` 的 `[0.16-0.1]` 一节。

## 9. 双版本执行合同

本节定义双版本共同合同：协议档案、安全通道与身份、签名会话、初始化与卡内随机数、熵混合、恢复出厂及错误映射。

### 9.1 卡片协议档案

`oms-signer-satochip` 定义后端专属的 `CardProfile { V0_12, V0_16 }`（通过 Rust 接口供组装层传入，不进入 `oms-signer-api`），由识别步骤唯一确定，之后贯穿该次贴卡的全部解析。

- 识别规则：SELECT 返回空数据时，再发 GET_STATUS，结果必须是 12 字节 `0.12 / 0.5`；SELECT 返回数据时，数据必须是 18 字节 `0.16 / 0.1`。其他组合、长度或版本一律 `UnsupportedProtocol` / `UnsupportedApplet`。
- 0.16 用 SELECT 返回的状态选择分支。状态未经认证，仍只用于选择分支或拒绝，不证明卡配置（第 2 节）。
- 签名、初始化和恢复出厂共用一个状态解析器，按档案返回同一结构（版本、PIN / PUK 剩余次数、2FA、已写种子、已 setup、NFC 策略、随机数策略），避免三处各写一份。0.12 的解析结果与现有三处实现逐项相同，由现有向量保证。
- 会话内档案锁定：同一会话后续贴卡识别出的档案必须与首次相同，否则按身份不一致处理并关闭通道。
- Android 识别或手动选中的卡型（`CardModel`，[04 第 3.5 节](../04-接口与规范.md#35-卡片模型与卡型规则)）作为"预期档案"传入各会话；自动识别与手动选择都只决定规则集，卡片实际档案不符时，在发送 PIN 前拒绝，并提示"卡片版本与所选不符"。

### 9.2 安全通道与卡身份

- 0.16 握手解析：在现有三段之后读取 `coordx_size` 与 32 字节坐标，要求随后正好到达响应末尾；用 authentikey 签名与该坐标恢复 Authentikey 公钥，并验证握手签名。长度、坐标或签名不符一律拒绝。
- **身份先于 PIN 与首次贴卡**：`0.16` 握手可在发送 PIN 前无歧义恢复 `Authentikey` 并验证持有签名者；首贴探针直接在零 PIN 下比对统一登记库或展示自报指纹供核对，二贴携锁定公钥（`authorize_locked`）验证新握手后再发送 PIN，不再走无认证先发 PIN 路径；通过后仍校验或按需交叉核对。若登记库已锁定身份，所有后续通道均先验握手再发 PIN。
- 请求帧、IV 规则、密钥派生与 0.12 相同；响应仍只有 IV、长度与密文，没有 MAC。

### 9.3 签名会话

- 流程：SELECT（0.16 校验状态：已写种子、已 setup、未开 2FA、NFC 策略为 0）→ INIT_SECURE_CHANNEL → VERIFY_PIN（P1=0）→ 首次贴卡时核对 `0xAD` → BIP32_GET_EXTENDED_KEY → 逐条 SIGN_TRANSACTION_HASH。
- 0.16 扩展公钥响应格式不变（`CHANGELOG.md` `[0.16-0.1]` "Refactoring and code cleanup" 一节），沿用现有解析，但由 0.16 向量重新固定。
- 每条签名前在同一次贴卡内先派生、核对预期公钥再签名（现状已如此）；`0x9C13` 映射为协议失败并结束通道，不自动重试。
- 签名结果仍由 core 按预期公钥独立验签（不变量 4），BIP86 使用 core 独立计算的输出公钥（3.4 节）。

### 9.4 初始化与卡内随机数（0.12 与 0.16 统一）

`0.12` 与 `0.16` 初始化统一使用同一个前台授权范围。设置、生成和写卡各使用独立贴卡通道；PIN 与锁定身份只保留在本次 Rust 初始化会话中，不保持 NFC 连接、不持久化。

| 操作 | 状态与授权 | 秘密处理 |
| --- | --- | --- |
| 设置卡片 | SELECT（0.12 含 GET_STATUS）→ 安全通道 → 必要时 SETUP → VERIFY_PIN → 核对 0x98、0xAD 与握手身份；不发送取熵命令 | 锁定身份、保留 PIN，关闭通道，进入来源选择 |
| 点击生成 | 新贴卡 SELECT → 用锁定 Authentikey 核对新握手 → 自动 VERIFY_PIN → `0.16` 发 GET_RANDOM（P1=0x20、P2=0），`0.12` 发 CHALLENGE_RESPONSE_PKI（`0x9A`，32 字节主机挑战） | `0.16` 要求解密后正好 32 字节；`0.12` 要求 `random32 \| sig_len(2) \| sig` 长度精确且用锁定 `Authentikey` 对 `"Challenge:" \|\| random32 \|\| host_challenge` 验签通过；CardRandom 经一次性句柄交给种子生成器 |
| 助记词页返回 | 页面返回／系统返回均到来源选择；不撤销卡上 SETUP | 清本轮助记词、显示缓冲、校验、passphrase、写卡材料及卡熵；保留 PIN 与身份 |
| 再点生成 | 再次新贴卡、新卡随机数、新手机输入 | 不调用复用旧卡熵的 regenerate 路径；旧回调与句柄不得推进新一轮 |
| 导入已有备份 | 不发取熵命令，保留同一初始化授权 | 清理上一轮生成材料，导入仍接受 12/24 词 |
| 确认写卡 | 先确认，再新贴卡核对锁定身份、自动 VERIFY_PIN、IMPORT_SEED 与独立读回 | PIN 授权只转移一次给写卡会话，成功响应通过核对即擦除种子；SETUP 结果未知按第 6 节处理，IMPORT 结果未知仅同卡重贴且报告为空才续写 |

`0.16` 卡随机数策略 1／2 不发送 GET_RANDOM，分别提示关闭／封锁；策略启用却返回 0x9C4A 时只提示功能不可用。`0.12` 的 12 字节状态无策略位，若 `0x9A` 返回 `0x6D00`/`0x6A81`/`0x9C4A` 同样按功能不可用处理。用户必须显式确认才可只用手机生成 24 词；`0x9C4B`、`0x9C06`、`0x9C21`、长度／解密／验签错误和其他非预期状态进入获取失败，不静默降级。掉卡、超时、Transport 等通信失败允许保留 PIN 并主动重试；非通信取熵失败擦 PIN，主动重试或后续写卡前需重新输入，不能改变锁定身份。错卡、档案不符和其他终止性错误结束授权，在发送缓存 PIN 前拒绝。每次贴卡最多提交一次 PIN，不自动重试。

生成来源必须与本轮状态绑定：混合路径缺卡熵、重复消费、已丢弃句柄均报错，不能隐式转成仅手机。仅手机回退确认按轮次失效，返回来源后再次生成仍须先尝试贴卡获取。旧轮次生成器和句柄主动清理，不依赖 GC 或最后一个 Arc；取消、失焦、失败终止、完成或进程退出清理当前秘密持有者。卡随机数不证明出厂身份或随机质量。

CardRandom 与 ExternalEntropy 集中于各自 secret 模块，Zeroizing、无 Clone、Debug 固定脱敏并有 Drop 擦除测试。自有缓冲以外的上游／编译器副本按 02 第 4 节边界处理。

### 9.5 熵混合与生成入口

两版卡共用 [04 第 5.2 节](../04-接口与规范.md#52-熵混合与生成入口) 的混熵算法、一次性句柄和失败处理。仅在卡熵不可用且用户明确确认后才允许手机单源生成。

### 9.6 恢复出厂（0.16）

在现有独立流程（第 7 节）内新增 0.16 档案，保留备份确认、目标标签防误换、结果未知只读检查和迟到回调丢弃。0.12 的五轮流程不变。

1. **识别贴卡**：SELECT 得到 0.16 状态（拒绝 2FA 卡，与 0.12 一致；允许已写种子或 PIN 锁定的卡；空白卡无需重置）→ INIT_SECURE_CHANNEL → 从握手恢复 Authentikey，与 `0xAD`（不需要 PIN）核对后锁定在会话内存中 → 关闭通道。同时记录平台 NFC 标签标识。
2. **用户确认**：备份及 passphrase 已保存、清除不可撤销。
3. **重置贴卡（一次）**：核对标签标识 → SELECT → INIT_SECURE_CHANNEL → 用锁定的 Authentikey 验证握手，不一致立即停止 → 记录"结果未知" → 在安全通道内发送 `B0 FD AA 55`（无数据）→ 要求外层 `9000` 且没有响应数据 → 同一次贴卡内发送明文 GET_STATUS，要求 setup=0、seeded=0、2FA=0，才显示完成。
4. 重置命令之后掉卡或读回失败时，进入"待只读确认"，另起贴卡只读检查；不自动重发 `0xFD`。仍显示已设置时，要求重新识别和确认后才能再试。
5. 不发送 PIN，不使用 PUK。0.16 的同卡核对由 Authentikey 握手签名提供，强于 0.12 的标签标识；但没有出厂证书链，仍不宣称认证了卡片来源。

`oms-ffi` 的 `CardResetProgress` 携带卡型与总步骤数（0.12 为 5，0.16 为 1），Android 按卡型显示"五轮移卡"或"一次贴卡"。

### 9.7 错误映射

| SW / 情况 | 新映射 |
| --- | --- |
| SELECT 的 `0x9C48` | `NfcDisabled`：NFC 不可用，需用读卡器和外部工具处理；SW 不区分关闭或封锁 |
| `GET_RANDOM` 的 `0x9C4A` | 功能不可用，走显式手机回退；关闭／封锁只按状态字段细分，状态原为启用则原因未细分 |
| SELECT 的 `0x9C49`、`GET_RANDOM` 的 `0x9C4B` | 固定版本对应命令的非预期 SW，失败关闭；不能当作已封锁的证据 |
| `0x9C13` | 派生密钥已失效，按协议失败结束通道 |
| `0x9C26` | 命令已废弃，内部错误（本项目不应发送） |
| 0.16 状态长度、取值或握手尾部不符 | `InvalidResponse`，结束通道 |
| 实际档案与所选版本不符 | `VersionMismatch`（卡型与配置不受支持时为 `UnsupportedVersion`），发送 PIN 前拒绝 |
| 后续贴卡的握手无法用锁定 Authentikey 验证（0.12 与 0.16） | 会话层报告卡片身份不符（`InvalidCardIdentity`），发送 PIN 前拒绝并结束通道 |
| 后续贴卡（续签、改账户、下一笔交易）读取账户发现与当前钱包不符（主指纹、路径、父指纹、链码或账户公钥任一不同） | 会话层报告 `CardWalletMismatch`，结束通道、清除会话 PIN，不安装授权，保留原钱包 |
| 后续贴卡读取账户时掉卡、超时或传输失败 | `CardChannelFailed`，按可续签中断处理并保留会话 PIN（限 02 第 2.2 节允许保留的情形） |

## 10. 修改 PIN

授权与提交状态见 [04 第 5.3 节](../04-接口与规范.md#53-跨卡族-pin-修改与-keycard-puk-解锁)。

**Satochip `CHANGE_PIN`（`INS 0x44`）**

- APDU 为 `CLA=0xB0, INS=0x44, P1=0x00, P2=0x00`（经 `PROCESS_SECURE_CHANNEL` 加密发送），载荷 `[old_len(1) || old_pin || new_len(1) || new_pin]`，长度规则与用户 PIN 一致为 4–16 字节。
- 依固定 Satochip Applet 源码，成功响应为空数据 `0x9000`（无响应 MAC）；错误状态字包括 `0x63C0 | remaining`、`0x9C02`（PIN 错误且无细化剩余次数时按卡状态收口）及 `0x6983`（PIN 已锁定）。Satochip 在 PIN 锁定后不支持应用内 PUK 解锁。
- **已登记与 `0.16` 卡片**：首贴零 PIN 验证或抽取 `Authentikey`；二贴输入旧 PIN 与新 PIN 后先以同一 `Authentikey` 验证新握手，通过后顺序发送 `VERIFY_PIN` 与一次 `INS 0x44`。
- **底层兼容路径（[卡片详情](../design/页面流程.md#我的卡片)不开放未登记卡）**：未登记 `0.12` Applet 不允许无 PIN 读取 `Authentikey`，须在 UI 明确提示首次验证暴露风险并由用户确认后（`confirm_first_use_risk(true)`）才放行输入；二贴在单次安全通道内顺序执行 `VERIFY_PIN(old_pin)` → `EXPORT_AUTHENTIKEY (INS 0xAD` Case-1 `B0 AD 00 00`，不论卡上是否已写种子均可读回 `x(32) || sig`) → 补验本次握手签名 → 发送一次 `INS 0x44`；全程不在手机或 Rust 跨贴留存 PIN。

## 11. 协议来源

[SatochipApplet](https://github.com/Toporin/SatochipApplet) / [pysatochip](https://github.com/Toporin/pysatochip) / [Satochip-Java](https://github.com/Toporin/Satochip-Java) / [SatochipSwift](https://github.com/Toporin/SatochipSwift)
