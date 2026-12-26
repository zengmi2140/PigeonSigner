# Satochip 协议事实与解析合同

> **读者**：`oms-signer-satochip`、`oms-pcsc` 的实现者与独立复核者

本目录固定与专用测试卡只读状态相符的 Satochip 协议 `0.12` / Applet `0.5` 来源，并整理可由解析器测试执行的公开协议事实。根 `sources.json` 记录精确 commit、tag、文件路径、摘要和许可证；`v0.16/sources.json` 是独立 profile，不能与根清单或缓存串用。本项目只记录字段与行为，不复制或翻译上游实现代码。此前开发准备文档固定的 Applet commit `048d789af6581d0391a1581358f28db0c4915230` 声明协议 `0.16` / Applet `0.1`，不能作为本测试卡的线格式依据。

`protocol-facts.json` 收录字段顺序、长度约束、外层 SW、首次身份引导与首次通道绑定、账户派生响应、状态配置和签名命令形状。`crypto-vectors.json` 收录由 OpenSSL 3.6.3 与 CPython 标准库独立生成/复核的合成握手、ECDH、KDF、普通请求、首次 PIN 请求与响应预期；其中 PIN 字节和私钥值仅供公开单测，绝不可用于真实安全通道。`signer-vectors.json` 收录由 OpenSSL 3.6.3 和 CPython 标准库生成的合成 Authentikey、状态、派生响应及签名响应；仅验证解析、身份绑定、命令顺序和返回值映射，不代表真实 BIP32 派生或真卡结果，且不包含生成这些签名的私钥。上述文件不是生产密钥或固定安全通道密钥的来源。由于卡片响应没有 MAC，不得要求任意密文篡改都能被检测。真实随机通道绝不复用测试值。

上述已提交向量中的 OpenSSL `3.6.3` 是生成时记录的历史来源事实。重新运行两个生成器时会读取并记录实际 `openssl version`，但本批没有把 OpenSSL 精确版本设为拒绝门；批准响应再加密和既有独立验签仍是生成前的护栏。

安全边界：匹配卡片版本仅对客户端到卡片的安全通道请求验证 HMAC-SHA1；卡片返回的加密响应没有 MAC。不得将它描述为双向认证或响应完整性保护。0.12 Applet 要求先验证 PIN 才能直接读取 Authentikey，手机产品不走这条路径（`docs/02-威胁模型与安全边界.md` 第 5 节）：首贴不发送 PIN，由同一连接内连续两次握手的签名恢复唯一的 Authentikey，用户确认并锁定后，二贴先按锁定的 Authentikey 验证新握手，再发送 PIN。恢复只证明对端持有该身份私钥，不证明卡片真伪或来源。桌面 CLI 与硬件测试仍可先验 PIN 再读取 Authentikey 并补验握手，此时首个 PIN 请求的对端身份未认证，主动中间人可能读取或篡改 PIN。BIP32 钱包主指纹另由 core 核对，不能代替卡身份（见 [Satochip 协议](../../docs/protocols/Satochip.md)）。握手与派生字段中的签名按固定源码格式验证；无效、截断、长度矛盾、异常填充和非成功 SW 必须失败关闭。GET STATUS 与外层 SW 未经认证，只能作为拒绝/提示信号。每条交易签名仍由 `oms-core` 用预期公钥独立验签。

字段、SW 与支持格式以 `protocol-facts.json` 为当前机器可读合同；修改协议兼容范围须同步更新来源清单，并按 [05 第 2.1 节](../../docs/05-开发方法与验收原则.md#21-依赖与测试向量的来源审批)审批。

`m7-init-vectors.json` 固定初始化命令、状态、身份响应、`0x9A`（`challenge_response_pki`）卡内随机挑战-应答响应与错误分支。`generate-m7-vectors.py` 从对应根 `sources.json` 读取 `project`、`path` 与 `sha256`，核对 Applet 和 pysatochip（tag `v0.12.6`，含 `CardConnector.py` 与 `CardDataParser.py`）源文件摘要，再通过测试替身运行清单指定版本 pysatochip 的编码函数捕获公开 SETUP / IMPORT / `0x9A` APDU，并以 OpenSSL 确定性 ECDSA 对 `"Challenge:" || card_random32 || host_challenge32` 生成合成测试签名；摘要不匹配时在发送或输出前拒绝。有效身份响应复用已批准的 OpenSSL 合成样例；`wrong_authentikey_x_length` 提供满足解析器 44 字节最小长度的 31 字节零值坐标和零值尾部，在解析签名之前触发长度拒绝。其余状态与 SW 来自固定 Applet 源码，客户端额外拒绝规则与卡片实际拒绝分开标记。样例中 PIN、种子、密钥全是公开测试数据。复现：

在仓库根目录运行。将 `CARD_EDGE` 和 `CARD_CONNECTOR` 分别设为固定版本的 `CardEdge.java` 和 `CardConnector.py` 文件路径。`CardDataParser.py` 须与 `CardConnector.py` 同目录。示例将结果写入 `build/`，省略第三个参数会覆盖本目录的 `m7-init-vectors.json`。

```bash
mkdir -p build/satochip &&
python3 test-vectors/satochip/generate-m7-vectors.py "${CARD_EDGE:?请设置 CARD_EDGE}" "${CARD_CONNECTOR:?请设置 CARD_CONNECTOR}" build/satochip/m7-init-vectors.json
```

`m7-two-stage.json` 按负责人确认的统一会话流程固定正反向行为合同（保留历史文件名），供 Rust 单元测试读取。该合同来自项目要求，不是独立协议或真卡裁判；命令字节仍使用 `m7-init-vectors.json`，修改须按 05 第 2.1 节审批。

这不是模拟卡或真卡执行结果。首次握手身份不证明卡片来源；两次握手恢复身份的源码依据与未测范围见 [Satochip 协议](../../docs/protocols/Satochip.md)与[使用真实资产前的安全要求](../../docs/02-威胁模型与安全边界.md#使用真实资产前)。

已提交的 `first-use-vectors.json` 由同目录 `generate-first-use-vectors.py` 调用当时的 OpenSSL 3.6.3 生成。当前重新运行会记录实际工具版本：先重新加密 `signer-vectors.json` 中已批准的根账户、Authentikey、输入公钥和签名响应并要求逐字节一致，再按首次通道的计数器布局输出账户读取与签名响应密文，以及一个未签署握手的合法自签名 Authentikey 反向样例（其私钥生成后即丢弃）。重新运行会换一个反向样例密钥，测试只读取已提交的文件。

`v012-identity-recovery.json` 固定 0.12 首贴身份恢复的正反例：同一张合成卡的首次握手、低 S 与高 S 的第二次握手，以及另一张卡的握手；两组用例应得出唯一 Authentikey，三组用例（重放同一响应、换卡等）必须没有结果。`generate-v012-identity-recovery.py` 用 OpenSSL 确定性 ECDSA 和 Python 标准库独立计算，不运行项目 Rust 代码，两次运行逐字节一致。Rust 与 Android JVM 测试读取同一文件。它不是模拟卡或真卡结果。复现：

```bash
python3 test-vectors/satochip/generate-v012-identity-recovery.py
```

`m7-readback.json` 固定公开备份对应的账户、父路径与 `/0/0` 派生响应，以及 IMPORT 返回的合成身份响应。`generate-m7-readback.py` 使用固定摘要 Ian Coleman 0.5.6 的内嵌 bitcoinjs 和 Python 标准库 PBKDF2 生成，签名者为测试专用 Authentikey（与既有握手一致）；账户与子公钥须匹配 `m7-init-vectors.json` 与 `m7-two-stage.json` 的合同。生成器不运行项目 Rust 代码。它验证测试替身的读回合同，不代表真实 Applet 或卡片执行。复现时设置 `OMS_DEV_TOOLS` 指向已有开发工具目录，执行：

```bash
python3 test-vectors/satochip/generate-m7-readback.py [输出文件]
```

`factory-reset.json` 固定恢复出厂公开协议及 [Satochip 第 8 节](../../docs/protocols/Satochip.md#8-恢复出厂)的客户端合同；来源沿用 sources.json 的 Applet c3baeb6b。真实 Applet 的模拟验证由 `ci/satochip-sim/` 覆盖，结果只写测试输出，不能替代物理 NFC/真卡。

`m7-readback-mainnet.json` 使用同一公开备份、固定 Coleman 摘要和合成协议来源，独立计算主网 `m/84h/0h/0h` 账户 xpub、父节点及 `/0/0` 子公钥。复现命令为 `python3 test-vectors/satochip/generate-m7-readback.py --mainnet [输出文件]`，不改变原 Signet 输出。Rust 测试检查主网读回匹配及实际请求路径，以有效但不同的 Signet 派生响应分别替换账户和子公钥，必须拒绝并保留结果未知状态。此向量不是主网真卡或 NFC 验收。

## 0.16 档案

现有根目录向量继续只描述 0.12 / 0.5，不移动或改写预期值。0.16 / 0.1 使用独立 `v0.16/` 目录：`sources.json` 固定 Applet `048d789` 与 pysatochip 0.18.5 `49d1100` 的 commit、文件摘要与许可证；源码不提交，由 `ci/fetch-satochip-upstream.sh` 取到忽略的 `build/upstream-src/`（或 `OMS_UPSTREAM_SRC_DIR`）并逐个核对摘要，手工获取与校验命令见[硬件卡验收第 2 节](../../docs/development/testing/硬件卡验收.md#2-satochip-双版本验收入口)。

0.16 的消费者从该 profile 的 `cache_subdir` 选择缓存，并按清单核对 Git commit 及每个声明文件的路径和摘要；`tag` 是清单记录的来源标签，不另以本地 Git 标签作为通过依据。不会回退到 0.12 的 `PYTHONPATH` 或把 0.12 缓存当作 0.16 来源。

`v0.16/generate-v016-vectors.py` 先核对缓存 commit 与摘要，再一次输出四个文件，两次运行逐字节一致：

| 文件 | 内容 |
| --- | --- |
| `protocol-facts.json` | 18 字节状态正反向样例、版本识别、握手尾部正反向样例、信封规则、`GET_RANDOM` / `0xFD` / 已废弃命令与 SW 上下文；标 `client_rule` 的是客户端额外拒绝，`negative_injection` 的是非预期 SW 注入 |
| `signer-vectors.json` | 三个合成安全通道（首次贴卡、同卡续签、外来卡）的握手、会话密钥、按计数器排列的请求与加密响应、账户与签名响应（含高 S 与规范化结果、错误密钥签名） |
| `init-vectors.json` | 固定 pysatochip 0.18.5 编码器捕获的 SETUP / IMPORT APDU，第一段计数器布局、`GET_RANDOM` 成功与长度/填充错误响应、卡内随机数结果分支及 [Satochip 第 5、6 节](../../docs/protocols/Satochip.md#5-初始化与写卡)第一段状态机合同 |
| `factory-reset.json` | 一次贴卡重置的识别、锁定身份握手、包装后的 `B0 FD AA 55`（来自 `card_reset_factory_v3`）与同次读回，及掉卡、身份不符、非空响应、读回仍已设置等负向脚本 |

合成密钥由公开标签经 SHA-256 推出，私钥标量不写入文件；签名用 OpenSSL 确定性 ECDSA（RFC 6979）并逐个复验，信封用 OpenSSL AES-128-CBC 与 CPython HMAC-SHA1。生成记录包含实际 OpenSSL 版本，运行需要工具支持这些命令，但没有新增精确版本门。会话密钥字段标 `test_only`，只供解析与计数器单测。卡片响应仍无 MAC。这些文件不是模拟卡或真卡结果；`GET_RANDOM` 没有 pysatochip 封装，其事实只来自固定 Applet 源码与模拟器。复现：

```bash
sh ci/fetch-satochip-upstream.sh
python3 test-vectors/satochip/v0.16/generate-v016-vectors.py [输出目录]
```

参考运行时可在不接触卡片的情况下只做来源检查：

```bash
PYTHONDONTWRITEBYTECODE=1 python3 ci/satochip-reference.py --profile 0.12 --check-runtime
PYTHONDONTWRITEBYTECODE=1 python3 ci/satochip-reference.py --profile 0.16 --check-runtime
```

0.12 的命令要求 `PYTHONPATH` 指向根 `sources.json` 匹配的源码；0.16 的命令从 `OMS_UPSTREAM_SRC_DIR` 和 `v0.16/sources.json` 的 `cache_subdir` 选择缓存。两档都会拒绝 commit、路径或摘要不符，禁止 0.12 与 0.16 profile 串用；`--check-runtime` 不导入参考库，也不访问卡片。

`change-pin-vectors.json` 固定 Satochip 0.12 与 0.16 共用的 `CHANGE_PIN` 命令（`B0 44 00 00`，载荷 `[old_len(1) || old_pin || new_len(1) || new_pin]`，PIN 长度 4–16 字节，成功返回外层 `0x9000` 空响应体及 `0x63CX` / `0x9C02` / `0x9C0C` / `0x9C04` / `0x9C0F` / `0x9C10` 状态字映射）。`generate-change-pin-vectors.py` 先分别校验 0.12（`sources.json`）与 0.16（`v0.16/sources.json`）固定源码摘要，再从固定 `pysatochip` 的 `CardConnector.card_change_PIN` 捕获实际编码字节并交叉校验两版 `Applet` 源码，摘要不符即停止生成。

```bash
python3 test-vectors/satochip/generate-change-pin-vectors.py
```

0.16 模拟器最小运行验证见 `sh ci/satochip-sim/build-v016.sh`，完整双版本验收步骤见[硬件卡验收第 2 节](../../docs/development/testing/硬件卡验收.md#2-satochip-双版本验收入口)。
