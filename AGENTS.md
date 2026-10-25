# AGENTS.md：Open Mobile Signer

每次开工前必读。这里只有文档索引和硬规则，理由在 `docs/`。

## 1. 项目一句话

一个运行在专用离线手机上的比特币 PSBT 签名器。核心逻辑用 Rust 写一份，Android（先）与 iOS（一年内）共用；第一版是种子模式（手机上的 SeedSigner），第二版加 Satochip 智能卡模式。代码主要由 AI 编写，正确性由外部工具裁判。

## 2. 文档地图

| 文档 | 内容 | 什么时候读 |
| --- | --- | --- |
| `docs/01-项目定位与路线图.md` | 定位、两个版本、路线图 | 向负责人解释设计决定时 |
| `docs/02-威胁模型与安全边界.md` | 威胁模型、防护范围、后端安全附录、安全要求清单 | 接触秘密、交易验证或任何后端之前 |
| `docs/03-架构设计.md` | crate 划分、依赖方向、技术栈、**依赖白名单**、代码复用与许可证 | 新增依赖或 crate、改模块边界之前 |
| `docs/04-接口与规范.md` | `Signer` 契约、平台 trait、第一版范围、PSBT 验证规则、二维码格式、Satochip 协议层 | 实现时逐条对照 |
| `docs/05-开发方法与验收原则.md` | 外部裁判表、机器护栏表、工作流程 | 写报告、建 CI、判断"做完没有" |
| `docs/06-实施计划.md` | 进度、各阶段操作与验收标准 | 每次开工：读第 1 节（含自主推进规则）与当前阶段 |

## 3. 架构不变量（违反任何一条即为缺陷）

1. **交易安全策略只有一份**，在 `oms-core`。PSBT 验证、找零核验、地址核验、签名计划、签名校验不得出现在其他 crate 或壳应用中。
2. **`oms-core` 不持有私钥，不知道种子、卡、NFC、PIN、APDU 是什么**，只通过 `oms-signer-api` 认识后端。
3. **后端只能拒绝，不能放行**。
4. **每条签名都由 core 用预期公钥独立验签**，通过后才记入进度并写入 PSBT。
5. **不信任 PSBT 自报的归属信息**。输入归属与找零只以当前钱包描述符独立派生核验；无法证明为找零的输出一律当作对外支付展示。当前钱包描述符只能由后端 `get_account` 读出并经用户确认指纹，不从二维码、PSBT、文件导入；授权与续签时核对后端账户与当前钱包一致（`04` 第 3.3 节）。
6. **签名计划在调用后端前生成并与会话绑定**。续签前核对账户与预期公钥；取消后的迟到回调一律丢弃。
7. **会话不跨重启**。取消、退后台超时、进程退出即结束。
8. **产品 Rust 逻辑不碰平台**。不联网、不碰文件系统（`oms-cli` 除外）、不打印；平台能力通过 trait 注入。桌面开发适配器 `oms-pcsc` 只负责实现 `CardChannel`，不进入手机发布依赖图（`03` 第 4 节）。手机上不持久化任何秘密或钱包信息。
9. **秘密只在 Rust 里活着**，自有秘密类型全部 `Zeroizing`，上游与编译器副本按 `02` 第 4 节分层处理；种子二维码在 Rust 侧解码；壳应用只以可清零的字节数组和整数短暂经手；会话结束即退出进程。
10. **依赖方向只允许自上而下**：`app-* → oms-ffi → {oms-core, oms-signer-*} → oms-signer-api`。后端之间不互相依赖；`oms-signer-seed-testing` 除桌面开发工具 `oms-cli` 外只能是 dev-dependency，且不得出现在 `oms-ffi` 的发布依赖图中。
11. **新增后端不修改 `oms-core`、`oms-signer-api` 与已有后端**。若必须修改，停下来报告。
12. **`Signer` 契约按卡片后端设计**：异步、逐条返回、可中断、可取消、可续签，不因某个后端较简单而简化。

## 4. 依赖与秘密

**依赖**

- 只用 `03` 第 6.1 节白名单里的 crate（`deny.toml` 强制）。新增或升级直接依赖由 AI 按 `05` 第 2.1 节审批并记入 `docs/reports/审批记录.md`，之后才能加。
- 不手写密码学；种子后端的 ECDSA nonce 用 RFC 6979。Satochip 由卡内实现生成 nonce，验收按 `06` 阶段 4 比对签名有效性。
- `Cargo.lock` 提交，不批量 `cargo update`。
- Android 不引入 Google Play Services、ML Kit、任何统计或崩溃上报 SDK。

**秘密**（助记词及词序号、种子、passphrase、扩展私钥、私钥、种子二维码的相机帧与解码字节、PIN、安全通道会话密钥）

- Rust：集中在各 crate 的 `secret` 模块，用 `Zeroizing`；不实现 `Clone`；`Debug` 固定输出 `"<redacted>"` 并有单元测试；不进 `Display`、错误、`panic!`、`String`、hex、可序列化结构；助记词只以词序号进入 Rust；`Drop` 时擦除并有单元测试。上游类型（`Xpriv`、`SecretKey`）做不到这些时按 `02` 第 4 节第 2 层处理，不宣称已清零。
- Kotlin / Swift：不用 `String` 承载秘密；字节数组传入 Rust 后在 `try / finally` 里 `fill(0)`；不进可恢复 UI 状态、存储、剪贴板、日志、崩溃报告、自动备份；相关页面 `FLAG_SECURE`；只用 App 内置键盘输入。

## 5. 禁止事项

- Rust 库 crate 不写 `println!`、`eprintln!`、`dbg!`、`log::*`；不手写 `unsafe`（`oms-ffi` 只允许 UniFFI 生成的）；`oms-core`、`oms-signer-*` 不用 `std::net`、`std::fs`、`std::process`、`std::env`。
- Manifest 不声明 `INTERNET`，`allowBackup` 保持 `false`。
- 测试助记词（`abandon × 11 + about`）、故障注入、测试夹具不进非测试代码。
- 不绕过、注释掉或放宽 CI 护栏；护栏本身有误时单独说明并等确认。
- 不改文档中的决策来迁就实现困难，先报告。不自行扩大当前阶段范围。
- 裁判未通过时不说"完成""已验证""可以用了"。按 `06` 区分内部候选包构建与完整功能验收：可以如实说"M3 内部候选 APK 已构建，机器护栏与发布包检查通过，仅供负责人无真实资金自测"；不得据此声称手机光学交易签名闭环已验收、真实资产安全或面向他人可用。
- 不搬运、不逐行翻译许可证不兼容的参照代码（见 `03` 第 7.3 节）。

## 6. 完成的定义

`cargo fmt --check`、`cargo clippy --workspace --all-targets -- -D warnings`、`cargo test --workspace`、`cargo deny check`、`./ci/check-all.sh` 全部通过；相关 `test-vectors/` 通过，新规则有正向与反向向量；报告已写出。之后按 `05` 第 3 节用外部裁判验收（能自动化的由 AI 操作，见 `05` 第 2.1 节），裁判通过才算对应范围验收完成。开发推进与完整验收分开，顺序按 `06` 第 1.1 节；等待人工光学/NFC 验收不阻塞独立开发，不得将待测记为通过。需要真卡的测试标记 `#[ignore]`，手动运行并在报告中注明。

## 7. 工作流程与报告

先读向量再写代码（没有向量先补，按 `05` 第 2.1 节审批并记录）→ 小步改动 → 测试先红后绿 → 桌面优先 → 与基准比对 → 错误要具体，不对外部输入 `unwrap()` → 不确定就问。

报告用中文：

```
## 做了什么
## 验证了什么（护栏各项结果；通过的测试向量；手动运行摘要，不含秘密）
## 还没验证什么（哪些裁判还没跑；需要负责人做什么）
## 已知问题与待决定（含新增依赖请求、需要更新哪份文档）
```

## 8. 文档规则

- 决策先改文档再改代码。一个事实只写在一处，其他地方引用。只写当前方案，需要理由时正面写"为什么选 X"。
- **文档已冻结。** 只在实践推翻了假设、出现了真实问题、或进入新阶段需要补细节时修改。新增规则的门槛：已经出过问题，或者以后改起来代价很大。
- 文档头部只写读者，不写版本号和日期，历史看 git。
- 阶段验收后更新 `06` 第 1 节，并在 `docs/reports/` 写测试报告。
- 文档用中文；代码标识符与注释用英文。

## 9. 常用命令

```bash
# 全部护栏（提交前必跑）
cargo fmt --check && cargo clippy --workspace --all-targets -- -D warnings && \
cargo test --workspace && cargo deny check && ./ci/check-all.sh

# 桌面裁判
cargo run -p oms-cli -- account --network signet --path "m/84h/1h/0h" --test-seed
cargo run -p oms-cli -- sign --psbt in.psbt --out out.psbt --test-seed [--fail-at 2]

# Android 产物
cargo ndk -t arm64-v8a -t x86_64 -o app-android/src/main/jniLibs build --release -p oms-ffi
```

## Agent skills

### Issue tracker

任务使用 GitHub Issues，通过 `gh` CLI 操作；外部 PR 不纳入分诊。见 `docs/agents/issue-tracker.md`。

### Triage labels

使用五个默认任务状态标签。角色映射见 `docs/agents/triage-labels.md`。

### Domain docs

采用单一上下文（single-context），共享项目术语与架构决策。读取规则见 `docs/agents/domain.md`。
