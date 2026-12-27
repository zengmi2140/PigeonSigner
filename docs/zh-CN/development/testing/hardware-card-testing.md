# 硬件卡验收

> **读者**：执行 Satochip、Keycard、脚本卡及物理光学验收的协作者与 Agent。

本文件收录桌面真卡、物理光学、Satochip 双版本、Keycard 固定来源和卡片专项验收入口。统一入口见[主指南](../testing.md)，Android 设备交互见[Android 设备验收](android-device-testing.md)。软件向量、脚本卡与模拟器的证据边界见[主指南第 4 节](../testing.md#4-记录与判断)。

真卡操作须取得负责人对目标卡和具体操作的明确授权。初始化、擦卡、PIN 猜测与耗尽计数不属于常规验证；测试用的环境变量开关只防误触，不代替授权。

**外部复现说明**：无实体卡也可运行全套软件向量与 Satochip 0.12／0.16 模拟器（见下文风险等级 0 入口）。自带无真实资金的空白或测试 Java Card、Satochip 或 Keycard 的协作者，可按对应风险等级的命令自行复现，并在提交兼容记录时注明手机系统版本、卡片来源、Applet 版本及实测用例。

## 按操作风险分级索引

执行命令前先确认风险等级与授权范围，再进入对应卡族章节：

| 风险等级 | 触卡 / 副作用 | 覆盖入口 |
| --- | --- | --- |
| 0. 零风险（无实体卡） | 不接触真卡、不改状态 | Satochip：[协议回归](#协议档案与签名回归)、[熵混合](#熵混合回归)、[完整模拟器](#完整模拟器与同卡对照)；Keycard：[固定来源与离线正反例](#3-keycard-固定来源入口)、[SELECT 向量](#select-向量)、[卡内熵](#卡内熵)、[钱包设置向量](#钱包设置)、[BIP86 向量](#bip86-schnorr-签名) |
| 1. 只读识别（不发 PIN） | 接触读卡器与卡；不发 PIN、不写卡、不耗次数 | Satochip：`ci/inspect-satochip-status.java`（[参考工具回归](#参考工具回归)）；Keycard：[v2 向量与 PC/SC 只读探针](#v2-向量与-pcsc-只读探针) |
| 2. 已授权账户读取与签名 | 消耗授权测试卡 PIN 验证（严禁猜测/重试）；不写种子、不擦卡 | Satochip：[桌面 Satochip 真卡](#桌面-satochip-真卡)；Keycard：[授权与账户读取](#授权与账户读取)、[Keycard 签名与离线裁判](#keycard-签名与离线裁判)（必带 `--out`，注意 `--case` 范围） |
| 3. 初始化、写卡与恢复出厂 | **改变卡片状态、不可逆清除卡内钱包与 PIN**；须单独明确授权 | Satochip：[桌面初始化与重置](#桌面初始化与重置)、[同卡对照（实体卡）](#完整模拟器与同卡对照)；Keycard：Android `CARD_RESET` / `KEYCARD_MANAGE` 专项验收 |
| 4. 手机物理光学闭环 | 真机 + 真卡 + 观察钱包；按候选包分别记录 | [物理光学](#物理光学)、[BIP86 验收构建与复验入口](#bip86-验收构建与复验入口) |

## 1. 真卡与物理光学

桌面与手机实测范围见[验收证据](evidence.md#4-桌面真卡与独立核验)。使用模拟卡时分别核对首贴、换卡、写卡前身份、登记结果与续签失败路径，判定范围见[手机 NFC 身份核对](evidence.md#手机-nfc-身份核对)。

复核入口为 `cardIdentityChecks`（同时设置 `OMS_SATOCHIP_SIM_CLASSPATH` 和 `OMS_SATOCHIP_SIM_V012_CLASSPATH`，核对两版均实际运行）及 `cargo test --locked -p oms-signer-satochip --lib seed_import_to_substituted_satochip_is_rejected_before_pin_or_seed`。不设置模拟器环境变量的普通 JVM 回归不能单独证明两版均已覆盖。

### 桌面 Satochip 真卡

- **何时运行**：改动涉及 Satochip 桌面真卡路径，且负责人已授权专用测试卡。
- **命令**：按准确用例名运行 `crates/oms-cli/tests/satochip_hardware.rs` 中标记 `#[ignore]` 的用例，不用全局 `--ignored` 批量触发 PIN 操作。例如：

  ```bash
  cargo test --locked -p oms-cli --test satochip_hardware \
    satochip_fresh_channels_account_and_digest_signature -- --ignored --exact
  ```

  `ci/satochip-regtest-e2e.py` 是真卡 CLI/Core 手动裁判入口。默认 0.12、P2WPKH。用 `--card-file` 指定独立的本地 Markdown 测试档案，字段沿用下表，不能传入BIP84 公开 JSON 档案。选择 `--profile 0.16` 时必须另指定档案，禁止复用默认 0.12 档案，可加 `--account-type p2tr` 检查 BIP86。Python 只核对文件元数据，Rust 从同一档案读取凭据。运行期间不得编辑或替换档案。
- **前置**：同一张已初始化、无真实资金的授权专用测试卡；退出 Sparrow 等占用 PC/SC 的程序；凭据按下表准备。`satochip_pysatochip_independent_judge` 另需 `sources.json` 固定的外部 Python 运行时。
- **不能证明**：手机 NFC、扫码与光学往返。

| 准备项 | 约定 |
| --- | --- |
| 本地文件 | `docs/local/stage4-test-card.md`，目录已被 Git 忽略；限制为本人读写（0600） |
| PIN | 字段名 `PIN`，英文或中文冒号后用反引号包住值；4–16 位 ASCII 数字。只使用已知正确 PIN，不猜测、不自动重试 |
| 可信卡身份 | 字段名 `测试卡 Authentikey（仅本地测试，负责人授权首次引导）`，值为反引号包住的 33 字节压缩公钥十六进制；必须有独立可信来源 |
| 钱包参考 | 字段名 `Sparrow 主密钥指纹` 与 `Sparrow BIP84 account tpub`，值同样用反引号包住；取自该卡对应的 Sparrow 观察钱包，账户路径为 `m/84h/1h/0h` |
| 独立工具 | 由对应 `sources.json` 固定：0.12 为 pysatochip v0.12.6，0.16 为 v0.18.5；`ci/satochip-reference.py` 以 `--profile 0.12` 或 `--profile 0.16` 配合 `--check-runtime` 核对来源，见 [Satochip 向量说明](../../../../test-vectors/satochip/README.md#016-profile) |

凭据值不写入文档、Issue、命令参数、环境变量或日志，也不读取本地凭据生成 PR 内容；字段格式与读取逻辑以 `satochip_hardware.rs` 为准。卡身份公钥与钱包主密钥指纹不能互相代替；不得自动运行 bootstrap 用例。PIN 仅由 Rust 可清零缓冲经私有管道或关闭回显后的 PTY 交付；独立 Python 裁判会短暂经手 PIN，不宣称其上游副本完全清零。

### 物理光学

使用待验收候选包和公开夹具，在实机上验证手机扫码、二维码回传、贴卡、移卡与供电表现。按候选包分别记录物理证据，页面测试只验证软件状态。负责人决定公开发布时，按[发布回归规则](release-testing.md#3-按改动回归与复用证据)执行。

## 2. Satochip 双版本验收入口

`sh ci/fetch-satochip-upstream.sh` 把固定源码取到 `build/upstream-src/`（`OMS_UPSTREAM_SRC_DIR` 可改），并按 profile 清单核对 commit、路径和摘要；缓存被忽略，不进 `check-all`。0.16 通过清单的 `cache_subdir` 选择缓存；0.12 由调用者提供 `PYTHONPATH`，须指向根 `sources.json` 的 commit `05829eb`，不能误用其他 tag 的同名目录。两档不互相回退，也不能互相代替。

脚本不可用时可手动取得相同的固定源码，结果须与 `sources.json` 逐项摘要一致：

```sh
repo=/path/to/PigeonSigner
dir=${OMS_UPSTREAM_SRC_DIR:-$repo/build/upstream-src}
mkdir -p "$dir"
git clone --quiet https://github.com/Toporin/SatochipApplet.git "$dir/SatochipApplet-048d789"
git -C "$dir/SatochipApplet-048d789" checkout --quiet --detach 048d789af6581d0391a1581358f28db0c4915230
git clone --quiet https://github.com/Toporin/pysatochip.git "$dir/pysatochip-49d1100"
git -C "$dir/pysatochip-49d1100" checkout --quiet --detach 49d1100054f010baae952fe1f0c1104958c0a07b
(cd "$dir/SatochipApplet-048d789" && shasum -a 256 CHANGELOG.md src/main/java/org/satochip/applet/*.java src/test/java/org/satochip/applet/SatochipTest.java)
(cd "$dir/pysatochip-49d1100" && shasum -a 256 pysatochip/CardConnector.py pysatochip/SecureChannel.py pysatochip/JCconstants.py pysatochip/CardDataParser.py)
```

| 命令 | 覆盖 |
| --- | --- |
| `python3 test-vectors/satochip/v0.16/generate-v016-vectors.py [目录]` | 重生成 0.16 协议、签名、初始化与重置向量，先核对缓存摘要 |
| `python3 test-vectors/bip/generate-card-entropy-mix.py [文件]` | 重生成熵混合向量，需 Node 与固定 python-mnemonic / Coleman 工具 |
| `sh ci/satochip-sim/build-v016.sh check` | 在固定 jCardSim 上安装 0.16 Applet 做最小运行验证（SELECT、握手、包装命令、`GET_RANDOM`、`0xFD`）；不带参数只构建 |

### 协议档案与签名回归

- `cargo test --locked -p oms-signer-satochip`：运行 0.12 回归与 `tests_v016.rs`。后者重放状态、识别、握手、账户与签名向量，核对请求解密内容、MAC 与计数器，预期来自 OpenSSL / pysatochip；覆盖档案不符在 PIN 前拒绝、首次身份交叉核对、续签重新验 PIN、high-S 规范化与错误关闭。`profile.rs` 另检查只读识别的正反例（0.12 需 SELECT 加 GET STATUS，0.16 只需 SELECT）。
- 0.12 首贴身份恢复：`v012-identity-recovery.json` 覆盖两次握手得出唯一身份、重放同一响应和中途换卡时失败关闭，均不发送 PIN。Rust 与 Android `cardIdentityChecks` 共用该向量。设置 `OMS_SATOCHIP_SIM_V012_CLASSPATH` 后，`cardIdentityChecks` 另在固定的真实 0.12 Applet 上检查首贴读账户，以及换卡时不发送 PIN。模拟器结果不代替实体卡验收。
- FFI `cross_family_probe_tests`：核对每次识别及拒绝后通道被关闭。
- `cargo run -p oms-cli -- satochip-identify --simulator 0.12|0.16`：设置对应 classpath 后在模拟器上输出 `protocol`、`applet` 与 `model`，只读且不发 PIN。

### 恢复出厂回归

- `cargo test --locked -p oms-signer-satochip factory_reset_tests`：重放 0.16 识别、身份核对、加密重置与同次读回向量，检查异常响应、身份不符、掉卡与取消；同时运行 0.12 五轮及只读确认测试，以及 `new_auto()` 在首次 `inspect` 时自动定档、未知 Applet 不设档案。
- `cargo test --locked -p oms-ffi --lib factory_reset_tests`：FFI 标签防误换、档案与总步数，自动定档时识别前 `model` 为空、识别后带总步数。

### 初始化后端回归

- `cargo test --locked -p oms-signer-satochip initialization`：重放 0.12（含 `0x9A` `CHALLENGE_RESPONSE_PKI` 正反向）与 `v0.16/init-vectors.json`（`0x30` `GET_RANDOM`），覆盖卡熵获取、策略关闭与不可用回退、各类失败下的 PIN 生命周期、原卡重试、SETUP 结果未知、完成后禁止重试及取消竞争。重试通道替身只把外部固定明文重新封装到相应计数器，不用产品代码生成预期。
- `cargo test --locked -p oms-signer-satochip secret::card_random_tests`：脱敏、一次性字节转移与 Drop 擦除。

### 熵混合回归

- `cargo test --locked -p oms-card-provisioning`：重放 `card-entropy-mix.json`，逐例核对熵、24 个词序号、种子和 Coleman Signet 账户；覆盖手机随机源失败关闭、旧词清除、秘密类型脱敏与擦除。不证明卡随机数质量。
- `python3 ci/test-source-guards.py`：随机源、域标签、秘密构造与秘密类型派生规则的正反向源码护栏。

### FFI、CLI 与 Android 回归

- `cargo test --locked -p oms-ffi --lib entropy_tests`：固定模式、同句柄重复消费、discard/消费/取消竞争、迟到结果、随机源失败与完成后清理。
- `cargo test --locked -p oms-cli`：命令参数与默认 0.12 路径。
- Android JVM：`cardInitChecks`、`cardResetChecks`、`cardErrorChecks` 覆盖统一初始化（两版共享卡熵、显式回退、重试、延迟定档与换另一版本卡拒绝）、重置页面状态与错误；`cardIdentityChecks` 覆盖入口进程的 Satochip 识别页（识别前不能继续、成功锁定版本、过期贴卡丢弃、失败才出现手动版本页）。助记词语义检查拒绝文本或描述中的 `card`、`setup` 等秘密词。Debug / Release 均须实际运行，不以编译测试 APK 代替。
- 设备门：`cardinit`、`cardreset` 套件见 [Android 设备验收第 3 节](android-device-testing.md#3-卡片流程与会话进程套件)；`card` 套件检查真实 FFI 在版本不符时不发送 PIN。

接入模拟卡的 JVM 检查需显式设置 classpath，未设置时跳过：

- `OMS_SATOCHIP_SIM_CLASSPATH` 设为 `classpath-v016.txt` 的内容后运行 `cardInitChecks`：Android 状态机经真实 FFI 连接 0.16 内存模拟卡，覆盖单会话初始化、熵混合生成与重新生成、一次重置、卡随机数关闭、通信中断和非通信故障重输 PIN。同一变量下 `cardIdentityChecks` 用公开 review 夹具覆盖账户切换途中取消与签名，并核对贴卡失败后界面会话 PIN 状态与 Rust `has_card_session_pin()` 一致（掉卡保留、卡片状态异常清除、会话结束视为不在）。
- 再把 `classpath.txt` 的内容赋给 `OMS_SATOCHIP_SIM_V012_CLASSPATH`，`cardIdentityChecks` 另覆盖钱包工作台空白卡建档：两版首贴识别、初始化后读回核验，以及秘密会话清理后不交接默认钱包。

### 桌面初始化与重置

桌面 `account` / `sign --card` 与 `card-init` 接受 `--card-profile 0.12|0.16`，默认 0.12。`card-init` 默认导入已有备份，`--words 12|24` 指定导入词数；`--generate` 显示新备份并要求完整重输，两版均固定 24 词且拒绝显式 `--words`。卡随机数只有获取失败可主动重试；不可用或放弃重试时须输入 `phone` 确认手机回退。秘密输入必须来自交互终端，生成时避免录屏和日志。

`card-reset` 是仅 0.16 的桌面开发入口：识别后输入 `erase` 确认，再次呈卡只执行一次重置并同次读回；结果未知时只可显式 `check` 读状态，不重发。PC/SC 没有 NFC 标签标识，CLI 复用后端锁定的 Authentikey 核对同卡，不得伪造标签调用 FFI；0.12 五轮流程使用 Android。PC/SC 缺少 `set_timeout` 能力，重置会话在识别前按 04 第 2 节返回 `Transport`，不得将模拟器通过记为 PC/SC 真卡重置成功。

按 `ci/satochip-sim/build.sh` / `build-v016.sh` 生成 classpath 后运行模拟器用例（设置 `OMS_SATOCHIP_SIM_DIR` 时改用对应目录）：

```bash
OMS_SATOCHIP_SIM_CLASSPATH="$(cat /tmp/pigeon-satochip-sim/classpath.txt)" \
  cargo test --locked -p oms-cli --bin oms-cli simulator_ -- --ignored --skip simulator_v016_
OMS_SATOCHIP_SIM_CLASSPATH="$(cat /tmp/pigeon-satochip-sim/classpath-v016.txt)" \
  cargo test --locked -p oms-cli --bin oms-cli simulator_v016_ -- --ignored
```

0.16 用例覆盖初始化导入、混合生成、FFI 授权及续授权、PIN 重试、显式回退、导入清理、取消后迟到响应、FFI 一次重置和桌面未知结果只读确认。

### 参考工具回归

`ci/satochip-reference.py` 在导入参考库及触卡前核对 profile 清单，规则见 [Satochip 向量说明](../../../../test-vectors/satochip/README.md#016-profile)。`ci/inspect-satochip-status.java` 按 SELECT 形状识别 12/18 字节状态并只读展示策略，`--check-status SELECT_HEX STATUS_HEX` 可离线重放。

```bash
PYTHONPATH=/path/to/pinned-pysatochip-05829eb \
  python3 ci/test-satochip-tools.py
```

工具回归需要两版匹配的参考源码及 `ci/toolchain.json` 规定的 JDK，检查 profile 选择、摘要篡改拒绝、单次显式 PIN、通道丢失不重发与状态正反向向量。只读探针展示的 2FA/NFC 关闭状态不代表允许签名或非接触会话。

### 完整模拟器与同卡对照

**完整模拟器**

- **何时运行**：改动涉及 Satochip 协议、初始化、签名或重置，需要两版模拟器联调时。
- **命令**：

  ```bash
  PYTHONPATH="$PWD/build/upstream-src/pysatochip-05829eb" \
  OMS_REFERENCE_PYTHON=/path/to/reference-venv/bin/python \
    sh ci/test-satochip-sim.sh
  ```

  脚本核对两版源码摘要，构建两版模拟器并执行全部 ignore 模拟器用例；Python 独立验签三路径签名并拒绝被改动的摘要。0.16 另覆盖两段初始化、GET_RANDOM、账户、签名及一次重置。
- **前置**：产品依赖之外的参考 Python 环境，须提供 `ecdsa`。
- **不能证明**：实体卡行为。

**副作用提醒**：以下命令会**对授权空白 0.16 测试卡执行初始化、写入公开测试种子、签名，并需在测后重置**。严禁对存有真实资金或未知状态的卡片运行。

**同卡对照（实体卡）**

- **何时运行**：需要 0.16 实体卡与固定 pysatochip 的同卡对照，且负责人已授权对目标无资金卡初始化、写入公开测试种子并在测后重置。
- **命令**：

  ```bash
  OMS_P8_PHYSICAL_CARD=initialize-public-fixture-and-reset \
  OMS_REFERENCE_PYTHON=/path/to/reference-venv/bin/python \
    cargo test --locked -p oms-cli --bin oms-cli \
    physical_v016_p8_public_fixture_and_reset -- --ignored --nocapture
  ```

  测试经生产 FFI 初始化并由后端签名，核对 Coleman 账户、固定 pysatochip 的指纹、xpub、三路径公钥与链码及双方签名；公开输出可归档。参考工具在显式 PIN 前完成通道建立，PIN 最多发送一次，掉通道不重试。
- **前置**：唯一 ACR39U 与空白 0.16 卡；参考环境另装固定 pysatochip 0.18.5 的 requirements（含 pyscard、cryptography 等）。用例不读取 `docs/local` 中的钱包或 PIN，公开测试钱包使用固定测试 PIN，禁止存入资金。
- **不能证明**：手机 NFC 与 PSBT/Sparrow/Core 互通。

测后清理调用 `ci/satochip-reference.py --profile 0.16 --reset-public-test-card`，须带同一授权变量、唯一 ACR39U，并以位置参数传入本轮 Rust 记录的 Authentikey。它先核对握手与卡身份，只发送一次重置、不恢复或重发通道，并读回空白状态。本轮未取得卡身份时拒绝自动清理，先人工核对卡状态；结果未知时只做只读核对，不重跑测试或清理命令。该清理结果不算产品 PC/SC 重置入口通过。

## 3. Keycard 固定来源入口

`sh ci/fetch-keycard-upstream.sh` 把四个固定 commit 取到 `build/upstream-src/keycard/` 并核对来源，详见 [Keycard 来源说明](../../../../test-vectors/keycard/README.md#fetching-and-verification)；缓存被忽略，不进 `check-all` 或产品依赖图。`check-all.sh` 常规执行不需要网络或缓存的离线正反例：

```bash
python3 ci/test-keycard-fixture-sources.py
```

下列 `test-vectors/keycard/generate-*.py` 生成器都需要固定缓存、不进 `check-all`；生成时断言的源码事实见 Keycard 来源说明的对应小节。向量本身由常规 workspace 测试执行。

### SELECT 向量

生成器为 `generate-select-vectors.py`。`cargo test -p oms-signer-keycard` 逐条执行 `select-vectors.json`：正例必须按声明识别，反例必须按声明拒绝。签名方式见 [Keycard 来源说明](../../../../test-vectors/keycard/README.md#select-vectors)。

### v2 向量与 PC/SC 只读探针

改动仅影响桌面识别、握手、加密响应及失败关闭时，常规 workspace 测试执行[固定 v2 向量](../../../../test-vectors/keycard/README.md#v2-vectors)。真卡探针先用固定官方 CLI `keycard --test-card --json info` 读证书，确认无 `certificate_verification_error`，再对同一授权测试卡运行：

```bash
cargo run --locked -p oms-cli -- keycard-probe --reader "ACS ACR39U ICC Reader"
cargo test --locked -p oms-cli --bin oms-cli keycard_probe::tests::keycard_read_only_hardware_probe -- --ignored --exact --nocapture
```

核对同一证书、身份公钥、测试 CA 分类与 v2 握手结果，记录卡型、读卡器、实际 Applet 来源和已执行命令。读卡器或测试卡未就绪时保持待测。

### 授权与账户读取

命令形状固定在 [`account-vectors.json`](../../../../test-vectors/keycard/account-vectors.json)（生成器 `generate-account-vectors.py`），账户字段以[官方 BIP32 测试向量](../../../../test-vectors/bip/bip32.json)为准。常规 workspace 测试用脚本卡覆盖：未信任卡与坏握手零 PIN、PIN 只发一次、错误 PIN 报剩余次数、PIN 后超时不重发、失败关通道、账户字段与向量一致、从不发送私钥导出与主链码命令。

真卡账户对照前，将已独立核对的目标卡完整压缩身份公钥（66 位十六进制）赋给 `KEYCARD_IDENTITY`。负责人持有的测试卡 PIN 仅在隐藏提示中输入。

```bash
cargo run --locked -p oms-cli -- keycard-account --reader "ACS ACR39U ICC Reader" \
  --trusted-card "${KEYCARD_IDENTITY:?set KEYCARD_IDENTITY}" --path m/84h/1h/0h --network signet
```

与固定官方 CLI 的同卡、同路径输出逐项核对主指纹、父指纹、账户公钥、链码与 xpub，任一项不一致即未通过。PIN 只在交互终端隐藏输入，不写入命令行或文件。桌面 Keycard 账户和签名命令须用 `--trusted-card` 指定完整身份公钥；`--production-ca` 仅供只读探针分类。

### Keycard 签名与离线裁判

仅对负责人明确授权的专用无资金测试卡及用例执行。准备已初始化的卡、PC/SC 读卡器、固定版本的 Bitcoin Core 和 Sparrow，退出占用读卡器的程序。脚本从本机 `docs/local/keycard-test-card.md` 读取目标身份公钥和测试 PIN，经 pty 响应隐藏提示。凭据缺失、身份不确定或 PIN 未知时保持待测，不猜测、不自动重试。

每次执行都用 `mktemp` 新建独立的 `--out` 目录，保留该次的 `summary.json`、分项结果与 PSBT。下例仅执行已获授权的 P2WPKH 单签，其他场景按表替换 `--case` 的值。

```bash
mkdir -p build/reports &&
out=$(mktemp -d build/reports/keycard-regtest.XXXXXX) &&
python3 ci/keycard-regtest-e2e.py --out "$out" --case p2wpkh
```

| 场景 | 可选的单个用例 |
| --- | --- |
| ECDSA 单签 | `p2pkh`、`p2sh-p2wpkh`、`p2wpkh` |
| BIP86 单签 | `p2tr` |
| 模拟中断续签 | `p2wpkh-resume`、`p2tr-resume` |
| 原生 P2WSH 2-of-2 多签 | `p2wsh-multisig` |

**批量与全量授权**。多个已授权用例可重复传入 `--case`。省略 `--case` 将执行表中全部七项，仅在负责人明确授权该卡全部场景时使用。脚本不会按授权范围自动筛选。

脚本启动离线 regtest（`-networkactive=0`），读取卡内账户并导入只读描述符，构造花费，由 `oms-cli sign --keycard` 签名，交给 Core 的 `finalizepsbt` 与 `testmempoolaccept` 判定。单签和续签另由无头 Sparrow（`ci/sparrow-single-sig`）独立验签并要求 `isSigned`。多签用卡片签一半，集成测试种子作为独立共同签名者补另一半。

续签用例由脚本向 CLI 传入 `--drop-after 1 --resume`，在第一条签名后模拟掉卡，同进程内重新识别并核对锁定身份，再次输入 PIN，只签未完成输入。结果只记为模拟中断。物理掉卡、换卡、NFC、手机光学往返、Sparrow 图形界面最终化和 4.0.1 真卡均须另行取证。手动续签按提示放回同卡并按 Enter。

### 卡内熵

向量为 [`challenge-vectors.json`](../../../../test-vectors/keycard/challenge-vectors.json)（生成器 `generate-challenge-vectors.py`）。常规 workspace 测试要求脚本卡按该形状返回 32 字节，长度不符与状态字拒绝都不产出熵句柄，且取熵不发送 PIN；混合后的 24 词与 [`card-entropy-mix.json`](../../../../test-vectors/bip/card-entropy-mix.json) 逐字节一致。贴卡顺序、失败重贴与 24 词约束由 Android JVM 检查覆盖。

### 钱包设置

向量为 [`wallet-vectors.json`](../../../../test-vectors/keycard/wallet-vectors.json)（生成器 `generate-wallet-vectors.py`，BIP39 种子由 Python `hashlib` 独立计算，账户取自官方 BIP84 向量）。常规 workspace 测试要求 bitcoin 库从该种子派生的账户与向量一致，并用脚本卡覆盖：单次 `LOAD KEY`、已加载钱包与错卡零 `LOAD KEY`、读回不符不重试、掉卡结果未知后只允许新连接只读核对、取消前不发送种子、种子与 `Debug` 擦除。`cargo test -p oms-ffi keycard_wallet_tests` 另检查 FFI 的一次性状态、PIN 重输、验证与清理。

### BIP86 Schnorr 签名

向量为 [`schnorr-vectors.json`](../../../../test-vectors/keycard/schnorr-vectors.json)（生成器 `generate-schnorr-vectors.py`，期望取自官方 BIP86 与 BIP341 向量）。常规 workspace 测试要求派生内部键与 BIP86 首地址一致、无脚本树 TapTweak 得到官方输出键，并用 secp256k1 验证官方 BIP341 签名；脚本卡覆盖单次 `SIGN`、奇偶内部公钥、命令绑定 sighash、tweak 与路径、计划输出键不符时不发命令，以及卡片返回错误内部公钥、坏签名或拒绝时都不推进度。`cargo test -p oms-ffi` 另检查 Keycard 账户类型包含 P2TR，并按后端实际能力拒绝不支持的账户。

### BIP86 验收构建与复验入口

产品构建已默认启用 Keycard `P2TR`；`oms-ffi` 中的 `keycard-bip86-acceptance` 特性当前在 Rust 侧为空特性，不构成功能门控。专用内部验收构建的证据仍与产品候选包分开记录：

```bash
cargo test -p oms-ffi --features keycard-bip86-acceptance --locked
"$OMS_GRADLE" -p app-android --offline -Poms.keycardBip86Acceptance=true assembleDebug assembleDebugAndroidTest
```

Gradle 属性仅接受 `true` 或 `false`，缺省为 `false`。它当前仅用于隔离验收 Debug 构建的产物目录和版本后缀：验收版只能构建 Debug，原生库写入独立目录，`versionName` 带 `-keycard-bip86-acceptance` 后缀，正式候选包检查会拒绝该后缀。`./ci/check-all.sh` 已包含两套 Rust 测试命令。

实体卡复验使用[Keycard 签名与离线裁判](#keycard-签名与离线裁判)的独立输出目录命令。单签指定 `--case p2tr`，续签另获授权后指定 `--case p2tr-resume`，两者均不得省略 `--case`。脚本读取 `m/86h/1h/0h` 账户，导入只读钱包并构造 Taproot 花费，由 `oms-cli sign --keycard --type p2tr` 签名后交 Core 与无头 Sparrow 判定；`p2tr-resume` 在第一条签名后模拟掉卡、同卡重新授权并只签未完成项。地址对照用 `test-vectors/bip/bip86.json` 核对软件派生，实体卡以同一 xpub 在 Core / Sparrow 导入后逐地址比对。

手机光学步骤：在最终候选包内选择 Keycard 的 BIP86 账户 → 导出账户二维码 → Sparrow 导入同路径账户并核对首个收款地址 → 构造 PSBT → 手机扫描并审核 → 输入本笔 PIN 并贴卡签名 → 回传已签名二维码 → Sparrow 最终化并由离线 Core 接受。发布前按[发布回归规则](release-testing.md#3-按改动回归与复用证据)复用目标卡片组合的有效证据或补验受影响的路径，缺少证据的组合保持待测。

### Android 两次贴卡

- `cargo test --locked -p oms-ffi keycard_tests`：探测句柄的确认、取消、过期、重复使用，以及换卡和握手失败时的 APDU。
- `cardIdentityChecks`：身份未确认时拒收并擦除 PIN 输入、协议失败后不开放 PIN、取消后拒绝迟到 NFC 回调。
- `keycardRegistryChecks`：用公开测试身份、SDK 向量与本机 OpenSSL 对实时握手签名，检查备份解析、恢复前确认、无 PIN 新握手、错卡拒绝、取消后回调、存储读写失败、损坏记录拒绝与确认重建；未登记风险授权中普通确认不能放行、取消或过期回调不发 PIN、二贴新握手后坏 CCM 标签即关通道。
- 工作区测试另检查首次及续贴均不保留 PIN、签名响应 CCM 失败时不交付签名或重发，以及公开钱包资料与 BIP84 向量一致。
- 设备套件 `keycardregistry`、`keycardunknown` 见 [Android 设备验收第 3 节](android-device-testing.md#3-卡片流程与会话进程套件)。

同卡两贴、换卡、风险确认、后续贴卡手输 PIN、独立账户核对与光学往返在实体卡上另行记录。

### 卡片识别与恢复出厂

- `cargo test --locked -p oms-signer-keycard reset_tests`：用脚本卡和 `generate-reset-vectors.py` 生成的固定向量检查无身份、主 Applet 与 IdentApplet 不一致、空白卡、无重置能力、确认拒绝、错卡与坏握手不发送命令、一次发送、掉响应后只读核对、取消与重复点击不重发，以及只读核对不写入。
- `cargo test --locked -p oms-ffi keycard_manage_tests` 与 `cargo test --locked -p oms-ffi factory_reset_tests`：FFI 卡型分派、标签目标、无身份结果、身份不符在握手前拒绝与进度字段。
- `keycardManageChecks`：管理入口识别分支、初始化状态、待核查标记的只读核查与解除、记录读写失败及迟到回调；`keycardRegistryChecks` 另检查写新身份前的登记库预检；`cardResetChecks` 检查 Keycard 发送前写入标记、已有标记时拒绝发送、只读核对后解除。
- 设备套件 `keycardmanage 0`／`1`／`2` 见 [Android 设备验收第 3 节](android-device-testing.md#3-卡片流程与会话进程套件)。

实体卡两次贴卡、真实 NFC 掉卡、恢复出厂后的状态核对与光学往返须人工记录。

### 生产 CA 只读取证（仅桌面探针参考）

产品端不启用生产 CA 自动授权，见 [02 第 6 节](../../02-threat-model.md#6-keycard-安全边界)。为桌面只读探针（`--production-ca`）独立核对实体官方生产卡时：

1. 准备来源明确、无真实资金的生产卡与 PC/SC 读卡器。记录卡型号、来源、已知 Applet 版本和读卡器；两版 Applet 都报告 `0x0400`，这个字段不能区分补丁版本。
2. 用清单固定的官方 CLI 执行 `keycard --card-ca <候选公钥> --json info`，再用文档冲突值单独对照。该命令只做 SELECT。确认两次都是同一张卡、报告 `0x0400`、具备 Secure Channel 能力且返回 98 字节证书；候选应匹配，冲突值应在 JSON 的 `certificate_verification_error` 报未知 CA。不能只看退出码。使用显式 CA，不得设置卡公钥白名单或测试卡选项。
3. 运行 `oms-cli keycard-probe --reader <读卡器> --production-ca <候选公钥>`，在同一连接上验证 v2 握手，确认卡持有证书对应的私钥。全程不得发 PIN、配对或写卡；未确认 v2 时立即拒绝。保留公开证书及裁判输出供复验，标明工具提交和覆盖的卡版本。官方针对目标 Applet 版本的明确更正也可作为固定锚的依据，但不能替代实卡握手验收。
