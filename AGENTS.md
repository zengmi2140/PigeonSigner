# AGENTS.md：Open Mobile Signer

每次开工前必读。本文件只做两件事：**告诉你该读哪份文档**，以及**列出每次都必须遵守的硬规则**。规则背后的理由在 `docs/` 里，这里只有结论。

## 1. 项目一句话

一个运行在专用离线手机上的比特币 PSBT 签名器。核心逻辑用 Rust 写一份，Android（先）与 iOS（一年内）共用；第一版是种子模式（手机上的 SeedSigner），第二版加 Satochip 智能卡模式。代码主要由 AI 编写，正确性由外部工具裁判，安全关键路径的改动另需人工审查（`05` 第 2.1 节）。以 MIT / Apache-2.0 双许可证开源，第一版发布时公开仓库。

## 2. 文档地图

| 文档 | 职责 | 读者 |
| --- | --- | --- |
| `docs/01-项目定位与路线图.md` | 项目是什么、为什么、两个里程碑、路线图。不含技术细节，可单独转发 | 任何人 |
| `docs/02-威胁模型与安全边界.md` | 威胁模型、防护范围、推荐用法、各后端安全附录、测试代码约束、安全要求清单 | 用户、审计方、AI |
| `docs/03-架构设计.md` | crate 划分、依赖方向、系统职责、架构原则、技术栈、**依赖白名单**、代码复用、目录结构 | 开发者、AI、审计方 |
| `docs/04-接口与规范.md` | `Signer` 契约与状态机、平台 trait、第一版功能范围、PSBT 验证规则、外部格式、**Satochip 协议层** | AI 实现时逐条对照 |
| `docs/05-开发方法与验收原则.md` | 角色分工、**安全关键路径与人工审查**、**外部裁判表**、**机器护栏表**、工作流程、排期方式 | 负责人、审查者、AI |
| `docs/06-实施计划.md` | **进度状态**、阶段 0–7 的操作与验收标准、里程碑表、验收清单 | 负责人与 AI 的日常工作台 |

## 3. 什么时候读哪份

| 情况 | 读 |
| --- | --- |
| 任何任务开始前 | 本文件全文；`06` 中当前阶段的"操作"与"验收标准"；`06` 第 1 节进度状态 |
| 实现或修改 `oms-core` 的验证规则、签名计划、合并验签 | `04` 第 1、3 节；`02` 第 1 节 |
| 实现或修改任何 `oms-signer-*` 后端 | `04` 第 1 节契约；`02` 对应的后端附录 |
| 接触种子、助记词、passphrase、PIN、任何秘密 | `02` 第 4、5 节；本文件第 6 节 |
| 新增依赖、新增 crate、改模块边界、改 `Cargo.toml` | `03` 第 4、5、6 节 |
| 做 Satochip 相关工作 | `04` 第 5 节；`02` 第 5 节；`06` 第 3 节；本文件第 10 节 |
| 实现 `QrCodec` / `QrScanner` / `CardChannel` 或壳应用 | `04` 第 2、4 节；`03` 第 4 节 |
| 建或改 CI、护栏脚本 | `05` 第 4 节 |
| 写报告、判断"做完没有" | `05` 第 3 节；本文件第 7、8 节 |
| 向负责人解释某个设计决定 | `03` 6.2 选型依据；`01` |

## 4. 架构不变量（违反任何一条即为缺陷）

1. **交易安全策略只有一份**，在 `oms-core`。PSBT 验证、找零核验、地址核验、签名计划、签名校验不得出现在任何其他 crate 或壳应用中。
2. **`oms-core` 不持有私钥，不知道种子、卡、NFC、PIN、APDU 是什么**。它只通过 `oms-signer-api` 认识后端。
3. **后端只能拒绝，不能放行**。后端不能让 core 未批准的任何内容被签。
4. **每条签名都由 core 用预期公钥独立验签**，通过后才记入进度并写入 PSBT。
5. **不信任 PSBT 自报的任何归属信息**。输入归属与找零只以已注册描述符独立派生核验。无法证明为找零的输出一律当作对外支付展示。
6. **签名计划在调用后端前生成并与会话绑定**。续签前核对账户与预期公钥；取消后的迟到回调一律丢弃。
7. **会话不跨重启**。取消、退后台超时、进程退出即结束。
8. **Rust 工作区不碰平台**。不联网、不碰文件系统（`oms-cli` 除外）、不打印、不依赖平台 API。平台能力通过 trait 注入。
9. **秘密只在 Rust 里活着**，全部 `Zeroizing`。壳应用只以可清零的字节数组和整数短暂经手，传入后立即填零。
10. **依赖方向只允许自上而下**：`app-* → oms-ffi → {oms-core, oms-signer-*} → oms-signer-api`。`oms-core` 不依赖任何后端；后端之间不互相依赖；`oms-signer-seed-testing` 只能是 dev-dependency。
11. **新增后端不修改 `oms-core`、`oms-signer-api` 与已有后端**。若发现必须修改，停下来报告，等负责人决定。
12. **`Signer` 契约按卡片后端设计**：异步、逐条返回、可中断、可取消、可续签。不得因为当前只有种子后端就简化成同步一次性返回。

## 5. 依赖规则

- 白名单在 `docs/03-架构设计.md` 6.1 与 `deny.toml`。不在白名单的 crate 一律不得引入，包括 `tokio`、`serde`、`rand`、`log`、`tracing`、`anyhow`、`reqwest`、`openssl`。
- **新增任何直接依赖**（含 dev-dependency）先停下来说明：解决什么问题、为什么白名单不够、候选 crate 的维护状况与许可证。批准并更新 `deny.toml` 后才能加。
- 不手写密码学。ECDSA nonce 用 RFC 6979，不自己喂随机数。
- 随机数只允许 `oms-signer-satochip` 通过 `getrandom` 获取，只用于安全通道临时密钥与 IV。
- `Cargo.lock` 提交；不批量 `cargo update`；升级单个依赖要说明理由。
- Android 依赖同理需批准；不引入 Google Play Services、ML Kit、任何统计或崩溃上报 SDK。

## 6. 秘密数据规则

秘密包括：助记词及其词序号序列、BIP39 种子、passphrase、扩展私钥、私钥、PIN、安全通道会话密钥。

**Rust 侧**

- 秘密类型集中在各 crate 的 `secret` 模块，内部数据用 `Zeroizing<Vec<u8>>` 或 `Zeroizing<[u8; N]>`。
- 秘密类型不实现 `Clone`；确需复制时提供显式方法并返回 `Zeroizing` 类型。
- `Debug` 固定输出 `"<redacted>"`；单元测试断言 `format!("{:?}", secret)` 不含秘密内容。
- 秘密不出现在 `Display`、错误字段、`panic!` 与断言消息中；不转 `String` / `&str`，不 `to_hex()`，不进任何会被序列化的结构。
- 助记词只以 BIP39 词序号序列（`Zeroizing<Vec<u16>>`）进入 Rust；`bip39` crate 启用 `zeroize` feature。
- 会话对象 `Drop` 时触发擦除；单元测试验证 drop 后缓冲区为零。

**Kotlin / Swift 侧**

- 禁止用 `String` 承载秘密。助记词逐词传序号（`Int`），SeedQR 字节与 passphrase 用 `ByteArray` / `[UInt8]`。
- 字节数组传入 Rust 后立即 `fill(0)`，用 `try / finally` 保证异常路径也填零。
- 秘密不进 `SavedStateHandle`、`onSaveInstanceState`、`SharedPreferences`、文件、剪贴板、日志、崩溃报告、自动备份。
- 承载秘密的页面设置 `FLAG_SECURE`；秘密输入只用 App 内置键盘。

## 7. 禁止事项

- 不在 Rust 库 crate 写 `println!`、`eprintln!`、`dbg!`、`log::*`；`oms-cli` 只输出非秘密内容。
- 不手写 `unsafe`。除 `oms-ffi` 外每个 crate 顶部 `#![forbid(unsafe_code)]`；`oms-ffi` 中 `unsafe` 只允许由 UniFFI 宏生成。
- 不在 `oms-core`、`oms-signer-*` 使用 `std::net`、`std::fs`、`std::process`、`std::env`。
- 不在 Manifest 声明 `INTERNET`；`allowBackup` 保持 `false`。
- 不把测试助记词、故障注入、测试夹具放进非测试代码。测试助记词只有一个：`abandon × 11 + about`，只在测试网络使用。
- 不在裁判未通过时说"完成"、"已验证"、"可以用了"。
- 不绕过、注释掉、放宽任何 CI 护栏。护栏报错先修代码；若护栏本身有误，单独说明并等确认。
- 不改文档中的决策（技术栈、契约形状、安全边界）来迁就实现困难；先报告。
- 不自行扩大当前阶段范围。第一版只签 P2WPKH 单签 PSBT v0；多签、Taproot、种子生成、BIP85 都不在第一版。
- 不搬运、不逐行翻译许可证与 MIT / Apache-2.0 不兼容或未声明许可证的代码（SatochipApplet、pysatochip、Satochip-Utils、SatochipSwift 只能阅读），见 `03` 第 7.3 节。
- 不在 `oms-core` 中出现"种子"、"助记词"、"卡"、"NFC"、"PIN"、"APDU" 这些概念。

## 8. 完成的定义

一个任务只有同时满足以下全部条件才算"可以交给裁判"：

1. `cargo fmt --check` 通过。
2. `cargo clippy --workspace --all-targets -- -D warnings` 零警告。
3. `cargo test --workspace` 全绿（需要真卡的集成测试标记 `#[ignore]`，另行手动运行并在报告中注明）。
4. `cargo deny check` 通过。
5. `./ci/check-all.sh` 通过。
6. 与任务相关的 `test-vectors/` 全部通过，新增的规则都有正向与反向向量。
7. 报告（第 9 节格式）已写出。

交给裁判之后，由负责人按 `docs/05-开发方法与验收原则.md` 第 3 节执行验收。裁判通过，任务才算完成。

## 9. 工作流程与报告格式

**流程**：先读向量再写代码（没有向量先补向量并让负责人确认）→ 小步改动 → 测试先红后绿 → 桌面优先 → 参照实现只当参考不逐行翻译 → 与基准比对而非自圆其说 → 错误要具体、不吞异常、不对外部输入 `unwrap()` → 不确定就问。

**报告**（用中文）：

```
## 做了什么
（改动的 crate / 模块，每处改动的目的）

## 验证了什么
- 机器护栏：fmt / clippy / test / deny / ci 脚本，各自结果
- 测试向量：通过了哪些文件
- 手动运行：如 oms-cli 命令与输出摘要（不含秘密）

## 还没验证什么
（哪些裁判还没跑；需要负责人做什么）

## 触及的安全关键路径
（改动了 `05` 第 2.1 节所列范围内的哪些文件；每处为什么要改。没有就写"无"）

## 已知问题与待决定
（未解决的问题；需要负责人决定的事；新增依赖请求；需要更新哪份文档）
```

## 10. Satochip 专项规则（第二版）

- 每个 APDU 响应检查 `SW == 0x9000`；其他 SW 映射为 `oms-signer-api` 的错误并中止当前输入。不吞、不重试。
- **不自动重试 PIN**。"未授权"类 SW 回到契约的"需要重新授权"状态。
- 每次重新贴卡重建安全通道；会话密钥与 IV 不复用。
- PIN 以 `Zeroizing` 持有，会话结束、取消、退后台时擦除并关闭通道。
- 不记录 APDU 明文、PIN、会话密钥。调试日志只在测试种子与测试 PIN 下、且仅在 `oms-cli` 显式开关下输出。
- 协议细节以 SatochipApplet 源码为准，pysatochip 为对照；两者不一致时报告。
- 只支持新版 Applet 的"直接返回完整公钥"路径；只支持未启用 2FA 的卡。

## 11. 文档同步规则

- **讨论得出的任何决策，先改对应文档，再改代码。** 对应关系按第 2 节的职责表：定位与路线图变化改 `01`；安全边界变化改 `02`；crate、依赖、技术栈变化改 `03`；契约、功能范围、协议细节变化改 `04`；裁判、护栏、流程变化改 `05`；阶段操作、验收标准、进度变化改 `06`。
- **一个事实只在一处**。其他文档用"见 `0X-xxx.md` 第 N 节"引用，不复制。发现重复先合并再改。
- **每份文档头部有版本号、日期、读者**。改动即升版本号并更新日期；改动历史交给 git，不写进文档。
- **文档只写当前方案**。不写"原来怎么做、后来改成什么"这类过程记录；需要说明理由时，正面写"为什么选 X"。
- **本文件只在索引或硬规则变化时改**。理由和长表格放 `docs/`，这里只放结论。
- 阶段验收通过后更新 `06` 第 1 节进度状态，并在 `docs/reports/` 写测试报告。
- 所有文档用中文；代码标识符、注释用英文。

## 12. 常用命令

```bash
# 全部护栏（提交前必跑）
cargo fmt --check && \
cargo clippy --workspace --all-targets -- -D warnings && \
cargo test --workspace && \
cargo deny check && \
./ci/check-all.sh

# 需要真卡的集成测试（Mac + USB 读卡器）
cargo test -p oms-signer-satochip -- --ignored

# 桌面裁判
cargo run -p oms-cli -- account --network signet --path "m/84h/1h/0h" --test-seed
cargo run -p oms-cli -- sign --psbt in.psbt --out out.psbt --test-seed
cargo run -p oms-cli -- sign --psbt in.psbt --out out.psbt --test-seed --fail-at 2   # 故障注入
cargo run -p oms-cli -- sign --psbt in.psbt --out out.psbt --card                    # 第二版，经 PC/SC

# Android 产物
cargo ndk -t arm64-v8a -t x86_64 -o app-android/src/main/jniLibs build --release -p oms-ffi
```

## 13. 目录速查

```
AGENTS.md                         本文件
docs/01..06-*.md                  文档，见第 2 节
docs/reports/                     测试报告、硬件清单、卡片说明、实测兼容表
crates/oms-core/                  PSBT、验证规则、描述符与地址、签名计划、合并验签、状态机
crates/oms-signer-api/            Signer 契约、CardChannel、能力、计划/结果、错误
crates/oms-signer-seed/           BIP39 / SeedQR、派生与签名、Zeroizing 会话
crates/oms-signer-seed-testing/   仅 dev：TestSeedSigner、故障注入
crates/oms-ffi/                   UniFFI 接口、后端工厂、回调映射
crates/oms-cli/                   桌面验证工具
crates/oms-signer-satochip/       第二版：APDU、安全通道、命令
crates/oms-pcsc/                  第二版，仅开发：PC/SC 通道
app-android/                      Kotlin / Compose 壳
app-ios/                          路线图：Swift / SwiftUI 壳
test-vectors/                     负责人与 AI 之间的合同
ci/                               护栏脚本，入口 ci/check-all.sh
```
