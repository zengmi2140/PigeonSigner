# Keycard 4.0 协议来源与身份锚

> **读者**：`oms-signer-keycard`、桌面只读探针的实现者与独立复核者

本目录固定 Keycard Applet 4.0 / 4.0.1 的协议来源、官方 SDK／CLI 版本、生产／测试 CA 锚，以及 SELECT 解析、分类和 Secure Channel v2 向量。`sources.json` 是本目录的机器可读来源清单；本项目只记录字段、行为与摘要，不复制、不翻译也不提交上游代码。真卡测试结果单独记录在 Issue 或 PR。

## 固定的来源

| id | 项目 | 版本 | 许可证 | 用途 |
| --- | --- | --- | --- | --- |
| `applet-4.0` | keycard-tech/status-keycard | tag `4.0`（commit `c1f85d6`） | Apache-2.0 | SELECT 返回的 98 字节证书与应用版本、Secure Channel v2 握手与信封、CCM 参数 |
| `applet-4.0.1` | keycard-tech/status-keycard | tag `4.0.1`（commit `37393a2`） | Apache-2.0 | 同版本的 SELECT 长度修正；两版都自报 `0x0400` |
| `sdk-keycard-go-v4.0.2` | keycard-tech/keycard-go | tag `v4.0.2`（commit `b08c0f5`） | MPL-2.0 | 官方客户端的证书解析、CA 锚、v2 握手与 CCM 实现 |
| `cli-keycard-cli-v4.0.1` | keycard-tech/keycard-cli | tag `v4.0.1`（commit `7c523fa`） | MPL-2.0 | 官方 CLI；`go.mod` 固定 SDK `v4.0.2`，并提供测试 CA 的选用与签发路径 |

清单逐文件记录 SHA-256。`ci/keycard_fixture_sources.py` 在加载任何夹具前核对 commit、工作区是否干净、每个文件摘要、版本声明与 CA 锚；任何一项不符即拒绝加载，不降级为警告。

## 版本声明

| 声明 | 位置 | 作用 |
| --- | --- | --- |
| `APPLICATION_VERSION = (short) 0x0400` | 两个 Applet 版本的 `KeycardApplet.java` | 4.0 与 4.0.1 同报 `0x0400`，客户端不能靠版本号区分二者 |
| `module github.com/keycard-tech/keycard-go/v4` | SDK `go.mod` | 确认 SDK 的主模块路径与所固定的 tag 一致 |
| `github.com/keycard-tech/keycard-go/v4 v4.0.2` | CLI `go.mod` | 确认 CLI 与固定的 SDK 版本是同一组合，避免 CLI 与 SDK 版本错配 |

## CA 锚与生产锚冲突

证书是 98 字节：33 字节压缩公钥 + CA 签名 `r`(32) + `s`(32) + 恢复号 `v`(1)。客户端用 `v` 从证书自身恢复 CA 公钥，再与可信锚比较，因此锚必须精确固定。

- **测试锚**：状态为 `confirmed`。文档、CLI 与 SDK 公钥一致。加载时使用已批准的 Rust `secp256k1` 库，从固定 CLI 源码内的公开测试标量推导公钥并复核。
- **生产锚**：文档值与 SDK 默认值的冲突仍标记为 `conflicting`。SDK 默认值与 Status 的 Keycard v2 发布公告一致，是唯一候选。两份官方网页公布的公钥字节、URL 与摘录摘要随清单固定；它们证明各来源公布了什么。生产候选和冲突值见[来源清单](sources.json)；启用条件与只读取证见[测试与验收](../../docs/development/测试与验收.md#10-keycard-固定来源入口)。

## SELECT 向量

`select-vectors.json` 固定 22 条 SELECT 响应：6 条正例、16 条反例。每条都记录完整响应字节（含 `9000`）、来源与预期。

- **正例**：4.0 与 4.0.1 同一状态的样本（4.0 的外层长度少报一字节，4.0.1 精确）、未初始化卡（无 `0x81` 标记、短格式长度、空密钥 UID）、LEE 模式与 3 次 PIN 剩余、其他签发者，以及把合成锚当作生产锚的分类样例。
- **反例**：版本字段后截断、证书中途截断、多一字节、多两字节、少报两字节、重复版本字段、重复证书字段、未知尾随字段、非法身份曲线点、证书长度 97、密钥 UID 长度 31、版本 `0x0401` 与 `0x0300`、外层标签错误、无法恢复的签名，以及「4.0 容错再少一字节」。
- **外层长度容错**：4.0 的 `selectApplet` 写 `off - lenoff - 2`，比实际内容少一字节；4.0.1 写 `off - lenoff - 1`。解析器只接受这一种少一字节形态，并要求字段恰好解析到响应末尾，因此多一字节仍会被拒——两条向量分别覆盖两侧。

`generate-select-vectors.py` 先核对固定源码摘要，再逐条断言源码里的事实（TLV 标签、`APPLICATION_VERSION`、能力位、`CERT_LEN`、状态位、以及两个版本各自的长度表达式），断言失败即停止生成。证书是真实的 secp256k1 对象：

| 证书 | 签名者 | 用途 |
| --- | --- | --- |
| `test_ca` | 固定 CLI 的测试 CA 私钥 `loadIdentTestCAKey` | 真实测试锚，恢复出的 CA 公钥即 `02587722…0743` |
| `synthetic_issuer` | 公开标签派生的测试专用私钥 | 其他签发者分类 |
| `synthetic_production_stand_in` | 公开标签派生的测试专用私钥 | 仅用于把该公钥注入为「生产锚」验证分类；不是真实生产锚 |
| `invalid_identity_point` | — | 身份公钥不在曲线上 |

签名使用 RFC 6979 确定性 nonce，两次生成逐字节一致。签名另有两道独立核对：生成时用 `openssl dgst -sha256 -verify` 逐条验签，测试时由已批准的 Rust `secp256k1` 库从证书恢复 CA 公钥并要求等于固定锚。复现：

```bash
sh ci/fetch-keycard-upstream.sh
python3 test-vectors/keycard/generate-select-vectors.py [--cache-dir DIR] [输出文件]
```

这些向量只覆盖 SELECT 的解析与分类，不含握手、PIN 或账户读取，也没有真卡结果。

## v2 向量

`v2-vectors.json` 由 Go 1.27.1 在固定的 keycard-go v4.0.2 模块中生成，SHA-256 为 `5639ca188ae98755e55be96013db6cd4b2b0b9dd2dc2f65e791a280083bacda7`。生成器调用 SDK 的 ECDH、HKDF、CCM 与 APDU 序列化实现，并用该模块固定的 go-ethereum v1.10.26 签名。密钥是公开的合成夹具；握手签名同时覆盖高 S 与低 S，应用状态字节按 Applet 布局固定。Applet 4.0 和 4.0.1 的 `SecureChannelV2.java` 摘要相同。

```bash
sh ci/fetch-keycard-upstream.sh
root=$PWD
(cd build/upstream-src/keycard/keycard-go-v4.0.2 &&
  go run -mod=readonly "$root/test-vectors/keycard/generate-v2-vectors.go") > /tmp/oms-keycard-v2-vectors.json
cmp /tmp/oms-keycard-v2-vectors.json test-vectors/keycard/v2-vectors.json
```

固定值核对握手签名、双向密钥、连续两次请求与响应、认证的内层拒绝和最后可用计数值。软件测试使用原始向量和逐字节变造的反例，覆盖错误签名、坏标签、重放、外层拒绝、无对应请求的响应、重复在途交换、计数耗尽及传输失败；这些反例不替代真卡。

## 账户与授权向量

`account-vectors.json` 固定授权与账户读取的命令形状：`VERIFY PIN` 与三条 `EXPORT KEY` 的完整内层 APDU（含 `m/0h/1` 的路径编码）、模板长度，以及「从不发送」的 `P2 = 0x00`（私钥导出）。生成器逐条断言固定 Applet 4.0 与 keycard-go v4.0.2 的指令号、P1/P2、6 位 PIN 长度、密钥模板标签，以及 Applet 拒绝扩展主密钥的表达式；断言失败即停止生成。

- **合成测试 PIN**：`246810` 只用于脚本卡片，不是任何真实卡的 PIN，也不得作为真实 PIN 使用。
- **账户字段的外部依据**：[官方 BIP32 测试向量](../bip/bip32.json)的 `bip32-vector1`。测试用脚本卡片按路径返回该向量的公钥与链码，再由后端组装 `AccountInfo`；断言主指纹 `3442193e`、父指纹 `5c1bd648`、账户公钥与链码都等于向量里 `m/0h/1` 的 xpub 字段。卡片算术由向量提供，后端只做指纹与组装。
- **导出形状**：Applet 4.0 的 `EXPORT KEY` 返回 65 字节未压缩公钥（`0x04 || X || Y`），公开导出模板 69 字节、扩展导出模板 103 字节；后端压回 33 字节。
- **签名形状**：同一清单的 `sign` 段固定 `SIGN` 的 `00 C0 01 00`、32 字节哈希 + 路径布局、`A0 81` 模板、65 字节未压缩派生公钥、DER 无 sighash 字节与卡片 10 层路径上限；`never_sent` 记录账户读取不发送的取值，Schnorr 签名见独立向量。
- **覆盖的行为**：未信任卡与坏握手零 PIN、PIN 只发一次、错误 PIN 报认证后的剩余次数、PIN 后超时不重发、失败关通道、空路径不发命令、从不发送私钥导出或主链码。

复现：

```bash
sh ci/fetch-keycard-upstream.sh
python3 test-vectors/keycard/generate-account-vectors.py [--cache-dir DIR] [输出文件]
```

真卡账户对照入口见[测试与验收第 10 节](../../docs/development/测试与验收.md#授权与账户读取)，本轮未执行。

## 取源与核对

```bash
sh ci/fetch-keycard-upstream.sh
```

脚本把四个固定 commit 取到 `build/upstream-src/keycard/`（`OMS_UPSTREAM_SRC_DIR` 可改），然后调用同一套核对；缓存可重建、被忽略、不提交，也不进入 `check-all`。只跑离线正反例（不需要网络或缓存）用：

```bash
python3 ci/test-keycard-fixture-sources.py
```

## 边界

- 本目录的合成向量不构成真卡、光学或安全审计结论。
- 来源变更、新增协议事实或调整锚必须按 [05 第 2.1 节](../../docs/05-开发方法与验收原则.md#21-ai-审批与-ai-操作裁判)审批，并同步 `sources.json`、`docs/03-架构设计.md` 第 6.1 节与锁文件。
- 上游许可证为 Apache-2.0 / MPL-2.0：只阅读或作为工具运行，不搬运、不逐行翻译代码。

## 公开身份备份向量

`backup-vectors.json` 中公钥取自 [SEC 2](https://www.secg.org/sec2-v2.pdf) 的 secp256k1 生成元压缩编码。检错码独立使用 OpenSSL 3.6.3 的 `openssl dgst -sha256` 计算，输入是 JSON 的 `checksum_input` 的 ASCII 字节；取结果前四字节。该向量核对字节格式和检错码，不证明备份来源可信。

## 自刷身份写入向量

`init-vectors.json` 的证书和两条 APDU 由固定 keycard-go v4.0.2 的证书与 APDU 实现生成；两个私钥是仅供测试的公开数值，不用于产品。生成器先核对固定源码、摘要与两个 Applet 版本的身份门禁、空身份响应和写入长度，再运行官方 SDK。向量用于核对字节与签名格式；脚本卡覆盖拒绝、掉卡、取消和只读恢复，不替代实体 NFC。

```bash
python3 test-vectors/keycard/generate-init-vectors.py /tmp/oms-keycard-init-vectors.json
cmp /tmp/oms-keycard-init-vectors.json test-vectors/keycard/init-vectors.json
```

## BIP86 Schnorr 向量

`schnorr-vectors.json` 固定 BIP86 签名所需的命令形状、响应封装与官方账户/签名期望。生成器先核对固定 Applet 4.0 / 4.0.1 的 `SIGN_P1_DERIVE`、`SIGN_BIP340_SCHNORR`、`hash(32) ‖ tweak(32) ‖ path` 布局、BIP340 私钥归一化（偶 Y）与 `88 40` 响应封装，再核对 keycard-go v4.0.2 的 `SignBIP341Schnorr`、`SignWithPathAndAlgo` 的 32→64 字节补齐与 `p1 = source | P1SignDerive`，断言失败即停止生成。

- **BIP86**：官方测试向量的助记词、首地址 `m/86h/0h/0h/0/0` 的内部键与输出键；种子由 Python `hashlib.pbkdf2_hmac` 独立计算。
- **BIP341**：官方 key-path 向量的内部键、tweak、sighash、64 字节签名与输出键；签名自带的 sighash 字节单独记录。
- **响应**：`A0 81 <len> 80 <65 字节未压缩内部公钥> 88 40 <R‖S>`。`80` 是未 tweak 的派生公钥，`88` 是 Applet 对 64 字节 BIP340 签名的封装。
- **Rust 测试**：用已批准的 bitcoin 库从种子派生内部键并核对官方 BIP86 输出键，用 secp256k1 验证官方 BIP341 签名；脚本卡以同一向量覆盖奇／偶内部公钥、单次签名、错误 tweak、错误输出键、坏签名与不推进度。

```bash
python3 test-vectors/keycard/generate-schnorr-vectors.py /tmp/oms-keycard-schnorr-vectors.json
cmp /tmp/oms-keycard-schnorr-vectors.json test-vectors/keycard/schnorr-vectors.json
```

向量只核对命令、响应与密码学期望，不构成实体卡签名或 Android 入口结论。

## 卡内熵向量

`challenge-vectors.json` 固定 `GET CHALLENGE` 的内层命令形状 `80 84 20 00 00`、P1 的合法范围 1–245、零长度与超长的拒绝状态字 `0x6A86`，以及两版 Applet 与官方 SDK 的源码事实。生成器先核对固定 Applet 4.0 / 4.0.1 的 `INS_GET_CHALLENGE`、`getChallenge` 的 P1 读取与上限检查、`crypto.random.generateData` 调用、`secureChannel.respond(apdu, len, SW_NO_ERROR)` 响应封装，以及 `processSecured` 中未初始化分支同样放行该命令的事实，再核对 keycard-go v4.0.2 的 `NewCommandGetChallenge` 与 `GetChallenge`，断言失败即停止生成。

- **不需要 PIN**：Applet 在 `pin == null` 分支也放行该命令，取熵与凭据无关；向量只固定这一源码事实，不证明实体卡行为。
- **响应认证**：卡内随机数在 Secure Channel v2 密文内返回并带 CCM 标签，命令本身不含主机提供的随机输入。
- **Rust 测试**：脚本卡按该形状返回 32 字节，覆盖长度不符、状态字拒绝与取熵不验 PIN；混合后的 24 词与 [熵混合向量](../bip/card-entropy-mix.json)的固定输入一致。

```bash
python3 test-vectors/keycard/generate-challenge-vectors.py /tmp/oms-keycard-challenge-vectors.json
cmp /tmp/oms-keycard-challenge-vectors.json test-vectors/keycard/challenge-vectors.json
```

向量只核对命令形状与源码事实，不证明卡内随机数质量，也不构成实体卡结论。

## 钱包写入向量

`wallet-vectors.json` 固定 BIP39 种子、BIP84 账户与代表性子公钥，以及 `LOAD KEY` 的命令形状。生成器先核对固定 Applet 4.0 / 4.0.1 的 `INS_LOAD_KEY`、`LOAD_KEY_P1_SEED`、`CHAIN_CODE_SIZE`、`KEY_UID_LENGTH`、`BIP39_SEED_SIZE`、种子长度范围、`pin.isValidated()` 前置条件与 `LOAD KEY` 返回 32 字节 key UID，再核对 keycard-go v4.0.2 的 `LoadSeed` 与常量，断言失败即停止生成。

- **种子**：由 Python `hashlib.pbkdf2_hmac("sha512", mnemonic, "mnemonic", 2048, 64)` 独立计算，与 Rust 产品代码无关。
- **账户期望**：官方 BIP84 测试向量的 `root_zpub`、`account_zpub` 与第一个收款公钥；生成器用 base58check 校验并解出公钥与链码，另把账户 zpub 转成标准 xpub 文本供 FFI 核对。
- **key UID**：主公钥的 SHA-256，用于核对 `LOAD KEY` 的响应与卡片随后报告的主公钥一致。
- **Rust 测试**：用已批准的 bitcoin 库从种子派生主密钥与 `m/84h/0h/0h`，逐项等于向量；脚本卡以同一向量返回导出，覆盖单次写入、已加载钱包与错卡零 `LOAD KEY`、读回不符与掉卡只读核对。

```bash
python3 test-vectors/keycard/generate-wallet-vectors.py /tmp/oms-keycard-wallet-vectors.json
cmp /tmp/oms-keycard-wallet-vectors.json test-vectors/keycard/wallet-vectors.json
```

向量只核对字节、命令形状与账户组装，不构成实体卡写入或 NFC 结论。

## PIN／PUK INIT 向量

`credentials-vectors.json` 固定 INIT 载荷 `PIN(6) || PUK(12)`、PUK 前 6 位（Applet 未显式收到胁迫 PIN 时的默认值）、默认重试次数与两种拒绝状态字。生成器先核对固定 Applet 4.0 / 4.0.1 的 `PIN_LENGTH`、`PUK_LENGTH`、默认次数、载荷长度检查与 `altPinOff = OFFSET_CDATA + PIN_LENGTH`，再核对 keycard-go v4.0.2 的 `buildInitData` 顺序与 `InitV2` 的空 shared secret；断言失败即停止生成。

```bash
python3 test-vectors/keycard/generate-credential-vectors.py /tmp/oms-keycard-credential-vectors.json
cmp /tmp/oms-keycard-credential-vectors.json test-vectors/keycard/credentials-vectors.json
```

向量只核对字节与默认值；Rust 脚本卡覆盖未登记或错卡零凭据、单次 INIT、结果未知只读核对、剩余次数与锁定、PUK 与 PIN 冲突重抽，不替代实体卡。

钱包 key UID 由 OpenSSL 将 BIP84 根公钥转换为 65 字节未压缩格式后计算 SHA-256。

## 恢复出厂向量

`reset-vectors.json` 固定 Keycard 4.0 / 4.0.1 的 `FACTORY RESET`：明文命令 `80 FD AA 55`（无 Lc、无 Le）、P1／P2 魔数、能力位 `0x10`、身份门禁 `6985`、错误 P1／P2 的 `6A86`，以及身份证书与私钥不在清除范围。生成器先核对 `sources.json` 的摘要，再断言两版 Applet 的命令号、魔数、能力位、`process` 的身份门禁、`factoryReset` 的清除项与「不触碰 `idCert`」、`shouldRespond` 依赖安全通道，以及 keycard-go v4.0.2 的 CLA `0x80`、命令形状、空数据不写 Lc、明文发送与 IdentApplet AID；断言失败即停止生成。

```bash
python3 test-vectors/keycard/generate-reset-vectors.py /tmp/oms-keycard-reset-vectors.json
cmp /tmp/oms-keycard-reset-vectors.json test-vectors/keycard/reset-vectors.json
```

Rust 脚本卡以同一向量覆盖识别分支、无重置能力、确认拒绝、坏握手、一次发送、掉响应后的只读核对与取消不重发。向量只核对命令与状态事实，不构成实体卡擦除或 NFC 结论。

## 修改 PIN 与 PUK 解锁向量

`pin-manage-vectors.json` 固定 Keycard 4.0 / 4.0.1 的 `CHANGE PIN`（`80 21 00 00 06 <6字节新PIN>`）与 `UNBLOCK PIN`（`80 22 00 00 12 <12字节PUK || 6字节新PIN>`）命令形状、前置状态条件（`CHANGE PIN` 要求先 `VERIFY PIN`；`UNBLOCK PIN` 要求 PIN 剩余次数为 0）、状态字映射（`0x63CX` PUK 剩余次数、`0x6983`、`0x6985`、`0x6A80`、`0x6A86`）以及避免新 PIN 与 PUK 前 6 位（默认胁迫 PIN）冲突的规则。生成器先核对 `sources.json` 摘要与两版 `KeycardApplet.java`、`keycard-go` 源码，断言失败即停止生成。

```bash
python3 test-vectors/keycard/generate-pin-manage-vectors.py /tmp/oms-keycard-pin-manage-vectors.json
cmp /tmp/oms-keycard-pin-manage-vectors.json test-vectors/keycard/pin-manage-vectors.json
```

向量只核对命令形状与源码事实，不替代实体 NFC 或真卡修改／解锁结论。
