# Satochip 0.16 支持与卡内熵混合实施计划

> **读者**：负责人，以及实现 Satochip 协议层、卡片初始化、恢复出厂和 Android 卡片流程的协作者与 Agent。

P0 已把已确认决定写入现行规范；P1 已完成来源、向量与模拟器最小验证（A-107）；P2 已完成后端档案、握手与签名的外部向量验收；P3 已完成恢复出厂后端与 FFI 的向量回归；P4 已完成初始化后端的卡内随机数与重试生命周期向量回归；P5 已完成种子后端熵混合及随机源失败和护栏回归；P6 已完成 FFI 模式/熵所有权、桌面工具、绑定及机器护栏，并通过两版模拟器组装回归；P7 已按 A-109/A-110 收尾；P8 已运行双版本完整模拟器、0.16 同卡 pysatochip 对照与机器护栏，证据及桌面重置限制见开发验收报告；P9 已由负责人在 Seeker 与最后交付 Release 上确认手测全部通过，并按 A-113 决定跳过该次手机签名 PSBT 的 Core 独立检查后收尾；跳过不记通过，记录及缺口见开发验收报告。相关权威文档为 [02](../02-威胁模型与安全边界.md)、[04](../04-接口与规范.md)、[05](../05-开发方法与验收原则.md) 与 [06](../06-当前状态与待办.md) ；冲突时以现行文档为准。接手的 Agent 先读第 3 节，按其中步骤取得固定版本的上游源码，再开始任何阶段。

> 本计划记录 A-106 阶段的实施依据。初始化获取时机、PIN 生命周期、两段同卡约束与重新生成流程已由 A-114 调整，现行合同以 [04 第 5.9.4 节](../04-接口与规范.md#594-初始化与卡内随机数仅-016) 为准；既有验收证据不外推为新流程已通过。

## 1. 目标与负责人决定

在保留现有协议 `0.12` / Applet `0.5` 支持且其初始化页面与生成逻辑完全不变的前提下，新增协议 `0.16` / Applet `0.1`（SatochipApplet `v0.16-0.1`）的签名、初始化和恢复出厂；0.16 初始化新生成助记词时混入卡内随机数，固定为 24 词。

| 编号 | 负责人决定 | 落地含义 |
| --- | --- | --- |
| D1 | 熵混合采用"两边各 32 字节再 SHA-256" | `entropy = SHA-256(域标签 ‖ 手机 32 字节 ‖ 卡 32 字节)`，结果作为 24 词 BIP39 熵；在手机 CSPRNG 正常、新鲜熵未泄露且 SHA-256 安全假设成立时，固定、重复或恶意卡输入不应削弱生成结果；不承诺手机被攻破后的保障（第 5.5 节） |
| D2 | 0.16 新生成的助记词只支持 24 词；导入已有备份仍接受 12 / 24 词 | 0.16 生成流程不出现词数选择；导入流程不变 |
| D3 | 0.16 卡内随机数不可用时，明确提示后只用手机随机数 | 0.16 卡关闭或封锁随机数功能、获取失败且用户选择不再重试时，生成前显示原因并要求确认，然后用手机 32 字节熵生成 24 词 |
| D4 | 0.12 与 0.16 并存 | 按卡片实际报告的版本选择协议档案，各自严格解析；未知版本一律拒绝 |
| D5 | 第二段写种子前，不核对卡与第一段是同一张 | 两段仍是独立的会话内首次信任，`02` 第 5.1 节"两个会话之间卡片身份不持久化"保持不变 |
| D6 | 0.16 版本页在真卡验收前也不标"实验支持" | 0.16 版本卡与 0.12 使用同样的可选样式；描述只写协议事实，不写"推荐""兼容性最佳"一类无证据表述；验收状态仍按 `06` 如实记录 |
| D7 | 0.12 的初始化页面不做任何调整 | 0.12 保留 12 / 24 词选择、默认 12 词、现有抄写指引与文案；不加卡内随机数提示；D2、D3 只对 0.16 生效 |

## 2. 范围

**做**

- 新增 0.16 卡片协议档案：版本识别、状态解析、安全通道握手、签名会话、初始化两段流程、一次贴卡恢复出厂。
- 0.16 初始化第一段结束前读取 32 字节卡内随机数（`GET_RANDOM`，INS `0x30`），交给种子后端混合。
- 0.16 新生成助记词固定为 24 词。
- 同步现行文档、测试向量、上游源码获取脚本、模拟器、参照工具、护栏、Android 页面与测试。

**不做**

- 0.12 初始化页面、词数选项、生成逻辑与文案的任何调整（D7）。0.12 只接受识别逻辑重构带来的内部代码移动，行为与向量结果不变。
- 0.16 的 Schnorr / Taproot、MuSig2、NDEF 设置（`SET_NDEF`）、卡标签、PIN 修改与解锁（含新版 UnblockPIN）、2FA 管理、功能策略修改（`setFeaturePolicy`）、出厂证书验证。
- 两段之间的卡身份核对（D5）。
- 0.13–0.15 或其他未固定来源的版本。
- 修改 `oms-core`、`oms-signer-api`、`Signer` 契约或交易安全策略。
- 新增 crate 依赖。SHA-256 使用 `oms-signer-seed` 已依赖的 `bitcoin::hashes::sha256`。

## 3. 固定来源与获取方式

### 3.1 固定版本与文件摘要

发布说明直接引用 [Satochip v0.16-0.1](https://github.com/Toporin/SatochipApplet/releases/tag/v0.16-0.1)；协议事实以以下固定 commit 的源码为准。

| 项目 | 版本 | 文件 | SHA-256 |
| --- | --- | --- | --- |
| SatochipApplet | tag `v0.16-0.1`，commit `048d789af6581d0391a1581358f28db0c4915230` | `CHANGELOG.md` | `1764fcdbbe5e1a13ca04c086679b56c3f60e68a596d343cd75f87f148d71bf24` |
| | | `src/main/java/org/satochip/applet/Satochip.java` | `11b70a80c6b85369ce23ccb5f1a9e335a924ae0ee74987e7640c73d27a6ad66c` |
| | | `src/main/java/org/satochip/applet/SecureChannel.java` | `16d6b507efeace53f44c5312d674c7f3b00933a714a08c3bb40f3b45299e49f1` |
| | | `src/main/java/org/satochip/applet/Secp256k1.java` | `3b6dc92ab26e0a8828689fa70accaec4e22676d4a50081ddafc75444fa309826` |
| | | `src/main/java/org/satochip/applet/Biginteger.java` | `02ec55e201cda9f47b9d5e6cfea3d5563f7a33d330b29a253ea2b42c46cef1df` |
| | | `src/main/java/org/satochip/applet/HmacSha160.java` | `b4eef43fd9126cfc77b4f650f13ed783cef1e9c9335e84dd9e8cd1f0ef66d0c6` |
| | | `src/main/java/org/satochip/applet/HmacSha512.java` | `196cffb5671f7a605d0b6628ecee59bdba3363b69e869d695f868c1246b70c5f` |
| | | `src/main/java/org/satochip/applet/SharedMemory.java` | `7c5e3555752cfdb0eaa8fdceb82ec738cbb8a9914456ff78f045bc5935bdc0f4` |
| | | `src/main/java/org/satochip/applet/NDEFApplet.java` | `03c5023e21ac6f58a2aab426992156cbaf54b3bec1e8289828b056597d034620` |
| | | `src/test/java/org/satochip/applet/SatochipTest.java` | `ae1a6c5596813920c2ed8ef105051ddae02cfe12ae924239db41133ccb64271b` |
| pysatochip | tag `v0.18.5`，commit `49d1100054f010baae952fe1f0c1104958c0a07b`（发布说明指定的配套版本） | `pysatochip/CardConnector.py` | `3a48fc36ffae3fb62904198b09efaa091164bd54e204a8295fba84fc78e57b44` |
| | | `pysatochip/SecureChannel.py` | `8c67d848337ff6175a6232d2d068ecc7fbd9ed741a643c443e654408796ce74a` |
| | | `pysatochip/JCconstants.py` | `a721b13dc721487f0099c87b70b4716b65779aa83586e53947e934028d87709c` |
| | | `pysatochip/CardDataParser.py` | `dc50feb42645aa7e241b863e947e9a7639304478b991b851f5186240fddcf9d0` |

上述摘要已在固定 commit 上实测计算。`CardConnector.py` 的摘要与现有 `sources.json` 中 pysatochip `8a6a9ec`（v0.18.6）真伪工具参考的同名文件一致，说明两个 tag 的该文件内容相同。pysatochip 0.18.5 含 `card_reset_factory_v3`，**不含** `GET_RANDOM` 封装，该命令的依据只有 Applet 源码、`SatochipTest.java` 与模拟器。

其余独立工具沿用已固定版本：python-mnemonic 与 Python `hashlib`（A-068），Ian Coleman BIP39 离线 bundle（已固定摘要），jCardSim `41511ec2a3d3dfa7a5fe2d07f5b4e56bc9c8dd56`（`ci/satochip-sim/build.sh`）。

### 3.2 上游源码放在哪里

上游源码**不提交进本仓库**：Applet 为 AGPL-3.0，pysatochip 为 LGPL-3.0，本项目只记录字段与行为，不复制、不逐行翻译源码（`03` 第 7.3 节）。为了让任何 Agent、任何机器都能拿到同一份内容，以"固定 commit + 文件摘要 + 获取脚本"作为唯一权威，本地目录只是可随时重建的缓存。

- **固定位置**：`${OMS_UPSTREAM_SRC_DIR:-<仓库根>/build/upstream-src}`。默认放在仓库内的 `build/`，已被 `.gitignore` 的 `**/build/` 规则忽略，不会误提交，换 Agent 但沿用同一工作区时可以直接复用；不放在 `/tmp`，因为 `/tmp` 可能被系统清理，也不放在 `target/`，因为 `cargo clean` 会删除它。
- **目录结构**：

  ```text
  build/upstream-src/
    SatochipApplet-048d789/   # git checkout, detached at 048d789af6581d0391a1581358f28db0c4915230
    pysatochip-49d1100/       # git checkout, detached at 49d1100054f010baae952fe1f0c1104958c0a07b
  ```

- **获取脚本**（P1 已新增）：`ci/fetch-satochip-upstream.sh`，沿用 `ci/satochip-sim/build.sh` 中 `checkout()` 的做法：不存在则 clone，检出固定 commit，确认 `HEAD` 与 commit 相同且没有本地修改，再按 `test-vectors/satochip/v0.16/sources.json` 逐个核对第 3.1 节的文件摘要，任一项不符即失败退出。脚本可重复运行；它不进入 `check-all`、产品代码或发布依赖图。
- **手动获取**（与脚本结果等价，脚本不可用时任何 Agent 都可以照做）：

  ```sh
  repo=/path/to/open-mobile-signer            # replace with the checkout root
  dir=${OMS_UPSTREAM_SRC_DIR:-$repo/build/upstream-src}
  mkdir -p "$dir"
  git clone --quiet https://github.com/Toporin/SatochipApplet.git "$dir/SatochipApplet-048d789"
  git -C "$dir/SatochipApplet-048d789" checkout --quiet --detach 048d789af6581d0391a1581358f28db0c4915230
  git clone --quiet https://github.com/Toporin/pysatochip.git "$dir/pysatochip-49d1100"
  git -C "$dir/pysatochip-49d1100" checkout --quiet --detach 49d1100054f010baae952fe1f0c1104958c0a07b
  (cd "$dir/SatochipApplet-048d789" && shasum -a 256 CHANGELOG.md src/main/java/org/satochip/applet/*.java src/test/java/org/satochip/applet/SatochipTest.java)
  (cd "$dir/pysatochip-49d1100" && shasum -a 256 pysatochip/CardConnector.py pysatochip/SecureChannel.py pysatochip/JCconstants.py pysatochip/CardDataParser.py)
  ```

  输出须与第 3.1 节逐项一致。
- **起草本计划时的临时副本**：`/tmp/satochip-applet-review`（Applet，已检出 `048d789`）与 `/tmp/pysatochip-review`（pysatochip，浅克隆 `v0.18.5`）。它们只存在于起草机器，可能已被清理，不作为任何阶段的输入；后续一律使用上面的固定位置。
- **引用约定**：向量生成脚本、模拟器构建脚本与参照工具都以命令行参数或 `OMS_UPSTREAM_SRC_DIR` 接收源码路径，读取前先核对摘要（与 `generate-m7-vectors.py` 相同），不在脚本中写死某台机器的绝对路径。报告中只记录 commit 与摘要，不记录本地路径。

## 4. 协议与设计权威入口

协议差异、状态码、身份握手、初始化等待与重试、熵生命周期、生成模式及恢复出厂合同已纳入 [04 第 5.8–5.9 节](../04-接口与规范.md#58-双版本协议差异)。原计划第 5.1–5.7 节分别对应 04 第 5.9.1–5.9.7 节；下文旧章节编号均按此映射阅读。安全边界以 [02](../02-威胁模型与安全边界.md) 为准。

## 6. 逐项改动清单

### 6.1 现行文档（P0，先于代码）

| 文件 | 改动 |
| --- | --- |
| `docs/reports/审批记录.md` | 追加 A-106：D1–D7、范围、随机数护栏规则调整（`05` 第 2.1 节第 5 条，需负责人确认）。P1 追加 A-107：0.16 来源、摘要、向量与获取脚本；必要时 A-108：0.16 模拟器工具 |
| `docs/06-当前状态与待办.md` | 第 4 节写入本任务与验收条件；完成后更新第 1、3 节的能力与限制 |
| `docs/02-威胁模型与安全边界.md` | 第 5 节：支持范围改为"0.12 / 0.5 与 0.16 / 0.1"，0.16 通道同样没有响应 MAC，0.16 握手可在 PIN 前恢复 Authentikey 但不构成认证。第 5.1 节"随机数"段分版本：0.12 原文不变；新增 0.16 段落（D1 的理由与边界、D3 回退、卡内随机数不可检验质量、固定 24 词）。第 5.2 节：0.16 恢复出厂需要安全通道、不需要 PIN、一次贴卡、Authentikey 同卡核对 |
| `docs/04-接口与规范.md` | 第 5.1 节命令表加 `0xAD`（0.16 无需 PIN）、`GET_RANDOM`、`0xFD`；第 5.2 节分档案说明握手响应；第 5.4 节第 2 条"派生缓存"改为按档案说明（0.16 派生只在本次连接有效）；第 5.6 节：识别规则、0.16 第一段 `GET_RANDOM` 步骤与回退表、生成词数改为"0.12：12 词默认、24 词可选；0.16：固定 24 词并混入卡内随机数；导入接受 12 / 24 词"；第 5.7 节拆为 0.12 与 0.16 两小节；新增"卡片版本识别"小节写明第 5.1 节规则 |
| `docs/05-开发方法与验收原则.md` | 第 3 节 Satochip 裁判行：按档案使用匹配版本的 pysatochip（0.12.6 / 0.18.5），`GET_RANDOM` 以 Applet 源码和模拟器为准；第 4 节随机数护栏行：卡内随机数只能经 `entropy.rs` 的混合函数进入 BIP39 熵 |
| `docs/03-架构设计.md` | 如文中描述初始化数据流，补"卡内随机数 → `oms-ffi` → `oms-signer-seed`"；依赖方向不变 |
| `docs/01-使用说明.md` | 版本选择；0.16 初始化的卡内随机数提示与回退、固定 24 词；0.16 一次贴卡重置；App 外贴卡可能弹出浏览器。0.12 段落不变 |
| `docs/design/页面流程.md` | 版本页启用 0.16；0.16 初始化跳过词数页，并加入卡内随机数结果提示；0.16 重置流程。0.12 分支不变 |
| `docs/development/测试与验收.md` | 上游源码获取方式（第 3.2 节）、pysatochip 0.18.5 运行环境、0.16 模拟器、按档案的命令与覆盖范围 |
| `docs/development/代码导航.md` | 档案模块、熵混合入口、获取脚本的位置 |
| `test-vectors/satochip/README.md` | 按档案组织向量的说明，指向第 3.2 节获取方式 |

P0 同步时，`02` 纳入第 5.4、5.5 节的熵安全性前提、主动清理与手机随机源失败边界；`04` 纳入第一段等待／重试、PIN 保留／擦除、命令上下文状态码、生成模式与一次性句柄契约；页面流程与测试文档同步相应状态和用例。审批记录同时纳入第 10 节已确认的审阅补充。

### 6.2 测试向量与获取脚本（P1）

- `ci/fetch-satochip-upstream.sh`：按第 3.2 节实现，读取 `test-vectors/satochip/v0.16/sources.json` 中的 commit 与摘要。
- 新增 `test-vectors/satochip/v0.16/` 目录；现有 0.12 向量保持不动。
- `sources.json`：第 3.1 节全部 commit、文件路径、摘要、许可证与 URL；把现有 `test-vectors/satochip/sources.json` 中 `048d789` 的"不匹配参考"说明改为指向 0.16 档案。
- `protocol-facts.json`：18 字节状态的正反向样例（长度、版本、各标志越界、PIN1 / PUK1 非零）；握手尾部的正反向样例（缺尾部、尾部长度不是 32、坐标与签名不匹配、多余字节）；`GET_RANDOM` 的请求编码与长度规则；`0xFD` 的请求编码、`P1` / `P2` 错误返回 `0x6A86`；已废弃命令返回 `0x9C26`；NFC 策略 SW。
- `signer-vectors.json`：0.16 账户、签名（含高 S）与身份响应，OpenSSL 合成，沿用 A-036 的方法。
- `init-vectors.json`：0.16 SETUP / IMPORT APDU（经固定 pysatochip 编码器捕获，方法同 `generate-m7-vectors.py`）、`GET_RANDOM` 成功、关闭／封锁均返回 `0x9C4A`、未授权 `0x9C06`、长度错误和非预期 SW 注入分支。
- `factory-reset.json`：0.16 识别、握手身份核对、重置、读回的完整脚本（`0xFD` 编码对照 pysatochip `card_reset_factory_v3`），以及掉卡、身份不符、非空响应、读回仍已 setup 等负向脚本。
- `test-vectors/bip/card-entropy-mix.json`：固定手机与卡 32 字节输入（全零、全 `0xFF`、递增序列、随机样本至少 4 组），预期混合熵和 24 词词序号由 Python `hashlib` 加固定 python-mnemonic 计算；至少一组再用 Ian Coleman 离线工具核对种子与 `m/84h/1h/0h` 账户 xpub。
- 生成脚本放在对应目录，以参数或 `OMS_UPSTREAM_SRC_DIR` 接收源码路径，先校验摘要，两次运行逐字节一致。

状态码向量按第 4、5.7 节区分命令上下文：关闭／封锁的 `GET_RANDOM` 均预期 `0x9C4A`，关闭／封锁的非接触 SELECT 均以 Applet 抛出 `0x9C48` 为依据；`GET_RANDOM` 的 `0x9C4B` 和 SELECT 的 `0x9C49` 只作为非预期 SW 注入测试。状态策略为 1 / 2 时客户端不发送 `GET_RANDOM`，状态为 0 却收到 `0x9C4A` 时只报告原因未细分的不可用。

补第一段状态机用例：通信与非通信失败后的 PIN 保留／擦除、重新输入 PIN 后重试、重试不重发 SETUP、完成后禁止重试、取消后迟到结果丢弃。熵向量补固定卡输入搭配不同手机输入，以及相同双输入产生相同结果的边界样例。

### 6.3 `crates/oms-signer-satochip`

| 文件 | 改动 |
| --- | --- |
| 新增 `src/profile.rs` | `CardProfile`、SELECT / GET_STATUS 识别、统一状态解析 |
| `src/apdu.rs` | 加 `INS_GET_RANDOM = 0x30`、`INS_GET_AUTHENTIKEY = 0xAD`、`INS_RESET_TO_FACTORY_V3 = 0xFD` 及 P1 / P2 常量 |
| `src/secure_channel.rs` | 握手解析按档案分支，0.16 解析尾部并恢复 Authentikey；更新模块注释中的版本说明 |
| `src/signer.rs` | `select_and_validate`、`validate_status` 改为调用 `profile.rs`；会话锁定档案；0.16 首次身份核对用 `0xAD` |
| `src/initialization.rs` | `select_status`、`parse_initialization_status` 改为调用 `profile.rs`；0.16 第一段新增 `collect_card_random` 步骤和结果枚举 `CardRandomAvailability { Collected, Disabled, Blocked, Unavailable, Failed, NotApplicable }`（0.12 恒为 `NotApplicable`，不发送任何新命令）；`Unavailable` 表示原因未细分的 `0x9C4A`；按 5.4 区分等待、重试与完成及 PIN 生命周期；对外只暴露可用性和一次性取走的 `CardRandom` |
| `src/factory_reset.rs` | 按档案分支：0.12 保持五轮状态机不变；0.16 新增识别、握手身份锁定、一次重置加同次读回 |
| `src/secret.rs` | 新增 `CardRandom([u8; 32])`，带脱敏 `Debug` 与擦除测试 |
| `src/error.rs` | 第 5.7 节的新错误 |
| 测试文件 | 按向量逐条先红后绿；补"新通道后必须重新验 PIN""断开后续签必须重新派生""SELECT 有数据却声称 0.12""0.16 卡上发明文 `0xFF`""0.12 初始化不发送 `GET_RANDOM`"等测试 |

### 6.4 `crates/oms-signer-seed`

| 文件 | 改动 |
| --- | --- |
| `src/entropy.rs` | 保留现有 `generate(word_count)`；新增 `generate_mixed(card)`，内部取 32 字节手机熵后按第 5.5 节混合 |
| `src/secret.rs` | 新增 `ExternalEntropy`（32 字节，`Zeroizing`、不可克隆、脱敏、擦除测试） |
| `src/generation.rs` | 保留 `generate` / `regenerate`；新增 `generate_mixed` / `regenerate_mixed`，固定 24 词 |
| `src/generation_tests.rs` | 现有 12 / 24 词用例不变；新增熵混合向量、固定 24 词、固定卡输入搭配新鲜手机输入的重新生成测试；相同双输入产生相同结果的边界测试；手机随机源在首次生成和重新生成报错时失败关闭、不沿用旧词或旧熵的测试 |

### 6.5 `crates/oms-ffi`

| 文件 | 改动 |
| --- | --- |
| `src/initialization.rs` | 第一段会话传入预期档案；新增 `card_random_availability()` 和 `retry_card_random(channel)`；新增不透明句柄 `CardEntropyHandle`（Kotlin 只持有句柄，看不到字节）；新增 0.16 专用构造 `CardInitGeneration::new_for_v016(entropy: Option<Arc<CardEntropyHandle>>)`：有句柄时混合，无句柄时只用手机随机数，两者都固定 24 词，`regenerate_v016()` 不接受词数；现有 `new(word_count)` / `regenerate(word_count)` 保留给 0.12，不改签名；选择导入时调用句柄的 `discard()` 擦除 |
| `src/factory_reset.rs` | `CardResetProgress` 增加 `profile` 与 `total_steps`；0.16 的 `reset_tap` 在同次贴卡内读回 |
| `src/card.rs`、`src/identity.rs`、`src/session.rs`、`src/backend.rs` | 传递预期档案；新错误类型 |
| `src/types.rs` | UniFFI 暴露的 `CardProfile`、`CardRandomAvailability` 与新错误枚举 |

依赖方向保持 `oms-ffi → {oms-signer-satochip, oms-signer-seed}`，两个后端不互相引用；`CardRandom` 到 `ExternalEntropy` 的转移只在 `oms-ffi` 内完成，转移后源缓冲立即擦除。

`src/initialization.rs` 按第 5.4 节实现句柄原子的一次性消费与主动清理，按第 5.5 节固定生成模式并拒绝跨模式入口。FFI 直接调用测试必须覆盖：0.16 对象拒绝旧 `regenerate(12)` 与 `regenerate(24)`、0.12 对象拒绝 `regenerate_v016()`、混合重新生成保留原来源；多个引用重复消费、消费已丢弃句柄、`discard()` 与生成竞争、取消与生成／随机数响应竞争、完成或失败终止后主动擦除。不得只以 Android 不调用旧入口作为约束证据。

### 6.6 `crates/oms-cli` 与桌面工具

- `src/card_init.rs` 等：按档案识别，错误文案改为列出两个支持版本；0.16 生成固定 24 词并混入卡内随机数，0.12 保留 12 / 24 词；0.16 一次重置。
- `ci/inspect-satochip-status.java`：识别 18 字节状态。
- `ci/satochip-reference.py`：按档案切换 pysatochip 0.12.6 / 0.18.5（`PYTHONPATH` 指向第 3.2 节固定位置下的源码）。

### 6.7 Android

| 文件 | 改动 |
| --- | --- |
| `ui/SignerApp.kt` | 版本页启用 "Satochip 0.16 · Applet 0.1"，样式与 0.12 相同，不加"实验支持"（D6）；描述只写协议事实；选中版本作为预期档案传入会话 |
| `session/CardInitFlow.kt` | `CardInitView` 增加 `profile`；`chooseGenerate` 按档案分支：0.12 进入现有 `WORD_COUNT` 阶段（不变）；0.16 跳过词数阶段，已取得卡内随机数时直接调用 `new_for_v016(handle)`，不可用时进入新增的 `CARD_ENTROPY_NOTICE` 阶段（原因加确认按钮，失败时提供重新贴卡 / 只用手机随机数）后调用 `new_for_v016(null)`；0.16 的 `regenerate` 调用 `regenerate_v016()`；选择导入时丢弃熵句柄；`UNSUPPORTED_PROFILE` 文案改为列出两个版本；新增 `PROFILE_MISMATCH`、`NFC_DISABLED` 问题 |
| `session/CardInitPorts.kt` | 新增 0.16 生成端口；0.12 端口不变 |
| `ui/CardInitScreens.kt` | 0.12 页面不变（保留 "12 个词 / 24 个词 / 改选词数"）；0.16 抄写指引页不显示"改选词数"，并显示熵来源（"手机 + 卡片"或"仅手机"）；新增 0.16 卡内随机数提示页 |
| `session/CardResetFlow.kt`、`ui/CardResetScreens.kt` | 按 `total_steps` 显示一次贴卡或五轮流程及对应后果文案；0.12 页面不变 |
| `session/CardErrors.kt` | 新错误映射 |
| `ui/SeedScreens.kt` | 导入页保留 12 / 24 词切换，不改 |
| androidTest：`EntryUiChecks`、`CardInitUiChecks`、`CardResetUiChecks` | 0.12 用例保持原样并继续通过；新增 0.16 脚本化通道（来自 `android-integration.json` 的 0.16 用例）：已取得卡内随机数、策略关闭回退、获取失败后重试、版本不符拒绝、0.16 无词数页、一次贴卡重置 |
| 单元测试 | `CardInitFlow` 状态机：0.12 路径与现状一致；0.16 无词数阶段、提示必须确认、熵句柄在导入或取消时被丢弃、0.16 不调用 0.12 生成端口 |

秘密规则不变：Kotlin 不接触卡内随机数字节；词序号仍只在显示页受控绘制。

Android 等待与重试按第 5.4 节执行：获取失败时第一段尚未完成；非通信失败后重试先进入内置 PIN 输入，再贴卡。补通信中断保留 PIN、非通信失败重新输入 PIN、重试不重复 SETUP、取消后迟到结果不推进页面的状态机与脚本化通道测试。仅手机回退确认后才结束第一段并构造生成器；选择导入直接清理熵并结束第一段，不要求用户确认生成回退。

### 6.8 护栏与模拟器

- `ci/check-source.sh` 与 `ci/test-source-guards.py`：`getrandom` 允许位置不变；新增规则"域标签与 `ExternalEntropy` 的构造只能出现在 `oms-signer-seed/src/entropy.rs` 和 `secret.rs`"；补正反向用例。新增或调整护栏须在 A-106 中由负责人确认。
- `ci/check-deps.py`、`deny.toml`：不变，P6 结束时确认没有新依赖。
- `ci/satochip-sim/`：新增 0.16 构建档，Applet 源码取自第 3.2 节固定位置（或由脚本按同一 commit 检出），编译 `Satochip`、`SecureChannel`、`Secp256k1`、`Biginteger`、`HmacSha160`、`HmacSha512`、`SharedMemory`（NDEF 应用可不安装）。P1 即完成最小运行验证：编译、安装并启动 Applet，SELECT 得到正确的 18 字节状态，完成安全通道握手；检查临时内存 EC 密钥回退与 RSA 乘法技巧自检，记录工具版本和原始输出。现有 jCardSim 不能运行时，按 `05` 第 2.1 节固定上游使用的 JCardEngine 作为第二个模拟器（A-108）。最小运行验证不替代 P8 的初始化、随机数、签名与重置完整脚本。模拟器只进 opt-in 测试，不进 `check-all` 或发布依赖图。

## 7. 外部裁判与验收标准

| 要验证的事 | 裁判 | 通过标准 |
| --- | --- | --- |
| 0.16 状态、握手、命令编码 | 固定 Applet 源码与 pysatochip 0.18.5 编码器生成的向量 | 全部正向通过、反向拒绝 |
| 0.16 卡端行为 | 0.16 模拟器 | 初始化两段、`GET_RANDOM`、签名、恢复出厂脚本通过；结果不替代真卡 |
| 账户与签名 | 同一张 0.16 卡分别用本项目与 pysatochip 0.18.5 导出账户，字段一致；同一哈希的签名分别通过独立验签；签名交易经 Sparrow / Bitcoin Core 裁定（`05` 第 3 节） | 一致且有效 |
| 熵混合与 24 词 | Python `hashlib` 加 python-mnemonic 计算的向量；Ian Coleman 离线工具核对种子与账户 | 逐字节一致 |
| 卡内随机数质量 | 无外部裁判 | 不作结论；只验证长度、来源唯一和混合规则 |
| 0.12 回归 | 现有全部向量、模拟器、androidTest 与设备门 | 全部保持通过，0.12 页面截图与现状一致 |
| 机器护栏 | `./ci/check-all.sh` | 全绿 |
| Android | 软件集成、Debug / Release 设备门 | 通过 |
| 真卡 | 负责人用无资金 0.16 测试卡人工验收 | 记录卡型号、Applet 来源与 CAP 摘要、逐项结果；`#[ignore]` 真卡用例显式运行并保存输出 |

## 8. 实施阶段

每个阶段结束时运行该阶段相关测试；进入下一阶段前不留红灯。提交按 [CONTRIBUTING](../../CONTRIBUTING.md) 的四节报告格式。

| 阶段 | 内容 | 完成条件 |
| --- | --- | --- |
| P0 决定与文档 | 写入 A-106，修改 `06` 第 4 节，按 6.1 修改 `02`、`04`、`05`、`01`、页面流程、测试文档 | 负责人确认修订后的安全边界与护栏规则 |
| P1 来源、向量与模拟器最小验证 | `ci/fetch-satochip-upstream.sh`，6.2 全部向量与生成脚本，6.8 模拟器最小验证；写入 A-107，必要时 A-108 | 在干净工作区取得全部固定摘要；向量脚本两次运行逐字节一致；记录 0.16 新测试预期失败；模拟器安装、SELECT 与握手通过，阻塞则记录原因和处理方案，不记阶段通过 |
| P2 协议档案与签名 | 6.3 中的 `profile.rs`、握手、签名会话、错误映射 | 0.16 协议与签名向量通过，0.12 测试全绿 |
| P3 恢复出厂 0.16 | 6.3 中的 `factory_reset.rs` 与对应 FFI | 0.16 重置向量与负向脚本通过，0.12 五轮流程测试不变 |
| P4 初始化与卡内随机数 | 6.3 中的 `initialization.rs`、`CardRandom` | 第一段各结果分支、PIN 生命周期、重试不重发 SETUP 与迟到结果测试通过；0.12 初始化不发送新命令；秘密类型测试通过 |
| P5 熵混合与 0.16 生成 | 6.4 全部改动，6.8 护栏 | 混合向量与手机随机源失败用例通过；0.16 生成只有 24 词；0.12 生成与导入 12 / 24 词测试不变；护栏正反向用例通过 |
| P6 FFI 与 CLI | 6.5、6.6 | FFI 模式约束、句柄重复消费／竞争／清理用例通过；`cargo test --workspace` 与绑定生成通过；无新依赖 |
| P7 Android | 6.7 | 单元测试、androidTest、Debug / Release 设备门通过；0.12 页面与现状一致 |
| P8 模拟器与对照 | 6.8 模拟器，pysatochip 0.18.5 对照，完整 `./ci/check-all.sh` | 模拟器脚本通过，对照一致，全部护栏绿 |
| P9 真卡验收与收尾 | 负责人真卡验收；写 `docs/reports/Satochip-0.16支持-开发与验收.md`；更新 `06` 第 1、3 节并移除完成的待办 | 按第 7 节记录；未测项写明，不记为通过 |

P2–P5 可在 P1 完成后部分并行；P5 的混合函数不依赖卡片，可以先做。

P1 模拟器阻塞须及时报告，不能推迟到 P8 才调查；不依赖模拟器的向量和实现工作仍可推进，但不得记模拟器验证通过。P1 的产品测试预期失败属于先红后绿的交接输入，不属于可以忽略的已有回归失败。

## 9. 风险

- **版本仍是 pre-release**：Applet 标签可能继续变动，向量一律绑定 commit `048d789`；新的 Applet 版本视为新档案，重新走 P1。
- **上游仓库不可用**：GitHub 仓库被删除或改写历史时，获取脚本会因 commit 或摘要不符而失败，此时停止并报告，不改用其他版本。是否另行保存只供本地使用的源码归档（不提交进仓库），由负责人决定。
- **实体卡**：市售卡可能不是 0.16，可能需要自行用 GlobalPlatformPro 把 CAP 装到空白 JavaCard。安装会清空卡片，只用无资金测试卡；GlobalPlatform 管理密钥与钱包 PIN 分开保管。
- **NFC 时延**：0.16 每次都从主密钥临时派生，`m/84h/1h/0h/0/i` 深度为 5，每条签名的卡内运算可能增加，需在实测手机上测连续签名与掉卡率，不外推到其他设备。
- **模拟器兼容**：jCardSim 可能不支持 0.16 用到的 3.0.4 临时内存密钥类型，可能需要额外审批 JCardEngine；P1 最小运行验证时即确认并记录，不延后到 P8。
- **pysatochip 没有 `GET_RANDOM` 封装**：该命令的裁判只有 Applet 源码、`SatochipTest.java` 与模拟器，报告中如实说明。
- **卡内随机数不可检验，响应无 MAC**：安全性前提见 5.5；复用卡内随机数不能弥补手机熵重复，手机随机源报错必须终止。文档与界面不得写"卡内随机数已验证"或"双重随机已认证"。
- **两个版本的生成规则不同**：0.12 仍可生成 12 词，0.16 固定 24 词。使用说明与页面流程须分版本写清，避免用户误以为两个版本行为一致。
- **App 外贴卡弹出浏览器**：专用离线手机上无网络，影响有限，在使用说明中提示。

## 10. 已确认事项

D1–D7 均已由负责人确认（第 1 节）。负责人另已确认本次审阅补充：按固定源码修正状态码、Rust 生成模式全生命周期约束、第一段等待与 PIN 重试边界、熵句柄一次性消费及并发清理、熵安全性前提与手机随机源失败关闭、模拟器最小验证提前到 P1。当前没有待确认事项；P0 已同步现行规范并写入 A-106；当前阶段进度见 06 与开发验收报告。执行中出现与本计划或现行文档冲突的情况时，停下来报告，不自行调整决定。

## 11. 完成后不得声称

- 不因模拟器或向量通过而声称 0.16 真卡兼容；只承诺实测过的手机与卡组合（`06` 第 4.2 节第 4 项）。D6 只决定版本页不加"实验支持"，不改变这一条。
- 不声称卡内随机数质量已验证，不声称安全通道响应有完整性保护，不声称认证了卡片来源。
- 候选包的对外表述按 AGENTS"禁止事项"最后一条与 `06` 第 2 节执行。
