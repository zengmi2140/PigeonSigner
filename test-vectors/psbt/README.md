# PSBT 测试向量

> 读者：实现与审查 `oms-core` PSBT 解析、交易安全规则与签名合并的人

全部是公开测试数据，不得往这些密钥打币。SeedSigner 与 ShieldSigner 数据的许可证见仓库根目录 `THIRD_PARTY_NOTICES.md`。

## 来源

| 文件 | 来源 | 固定版本 |
| --- | --- | --- |
| `bip174.json` | bitcoin/bips `bip-0174.mediawiki` "Test Vectors"：20 个非法、10 个合法、4 个签名器检查、13 个角色流程 PSBT | commit `c0c5aea4`，文件 sha256 `f2a8e1a9…d410` |
| `bip143.json` | bitcoin/bips `bip-0143.mediawiki` "Native P2WPKH" 示例：未签名交易、第 2 个输入的脚本与金额、sigHash、签名与公钥 | commit `c0c5aea4`，文件 sha256 `62bc7135…ebec` |
| `seedsigner.json` | SeedSigner `tests/psbt_testing_util.py` 的夹具与 `tests/test_psbt_parser.py` 的断言（金额、手续费、找零、输入金额核验、高费用阈值表） | commit `e92c4ea6`，两个文件的 sha256 见 JSON |
| `shieldsigner.json` | ShieldSigner `tests/psbt_suite_util.py` 的 `VECTORS` 预期表与 `tests/data/psbt_test_suite/`（psbt_faker 语料）中选出的 72 个文件 | commit `9cd8d6f0`，`psbt_suite_util.py` sha256 `d70ec116…2309`，每个 PSBT 文件的 sha256 写在对应条目 |

`signature-behavior/` 直接保存外部裁判的输入、原始返回与结论，不复制为新的预期。高 S 归一化分支用 `equivalent-high-s.psbt` 与 `original-low-s.psbt` 触发。

目录内容与角色：

| 文件 | 角色 |
| --- | --- |
| `sparrow-unsigned.psbt` | Sparrow 导出的未签名基线 PSBT |
| `original-low-s.psbt` | 基线签名放入 `partial_sigs` 的低 S 版本 |
| `one-byte-corrupted.psbt` | 在 `original-low-s.psbt` 上只改 R 的一个字节，DER 结构与 SIGHASH 不变 |
| `equivalent-high-s.psbt` | 同一签名把 S 替换为 `n - S` 的等价高 S 版本 |
| `sparrow-signed-finalized.psbt` | Sparrow 对低 S 输入的原始最终化导出 |
| `sparrow-high-s-finalized.psbt` | Sparrow 接受并最终化高 S 后的导出，final witness 保留高 S |
| `core-original-low-s-finalized.psbt` | Core 对 `original-low-s.psbt` 的最终化输出 |
| `core-already-finalized-high-s.psbt` | Core 对 Sparrow 已最终化高 S 文件的最终化输出 |
| `signature-behavior-cases.json` | 用例定义与构造方式 |
| `sparrow-results.json` | Sparrow 逐例原始结果 |
| `core-rpc-results.json` | Core 逐例原始返回 |

`original-low-s.psbt`、`one-byte-corrupted.psbt` 与 `equivalent-high-s.psbt` 由 `crates/oms-core/src/flow.rs` 的测试直接读取；其余 PSBT 是外部裁判的输入或输出留档，供复核，不参与自动测试。

## 签名裁判向量

`signature-behavior/` 固定公开测试钱包 `OMS Signet Integration`（指纹 `64d6b690`，账户 `m/84h/1h/0h`）上一笔 1000 sat 输入、600 sat 自转账、330 sat 找零、70 sat 手续费、`SIGHASH_ALL` 的观察结果。用例定义在 `signature-behavior-cases.json`，Sparrow 与 Core 的原始返回分别在 `sparrow-results.json` 与 `core-rpc-results.json`。

| 用例 | 输入表示 | Sparrow 2.5.2 | Bitcoin Core 31.1 离线裁判 |
| --- | --- | --- | --- |
| 原始 low-S | `partial_sigs` | 接受并最终化 | `finalizepsbt` 返回 `complete=true` |
| 单字节坏签名 | `partial_sigs` | 拒绝，提示 `Partial signature does not verify against provided public key` | `complete=false` |
| 等价 high-S | `partial_sigs` | 接受并最终化，重新保存的 final witness 仍保留 high-S | `complete=false` |
| Sparrow 已最终化的 high-S | final witness | 已最终化 | `analyzepsbt` 为 `is_final=false`、`next=finalizer`，但 `finalizepsbt` 返回 `complete=true`，且保留 high-S |

结论与适用边界：

- Sparrow 不能担任 low-S 的独立裁判；它能最终化等价 high-S。
- 对未最终化、签名位于 `partial_sigs` 的 PSBT，Core 能区分坏签名与 high-S，均返回 `complete=false`。
- 对已经含 final witness 的文件，Core 的 `complete=true` 不能单独作为签名有效或 low-S 的证明；从 final witness 恢复时应确认交易与公开签名未变，再交 Core 最终化。
- 交易执行层仍由 regtest 闭环的 `finalizepsbt` + `testmempoolaccept` 裁定。以上实验从未广播，也不证明测试网或主网接受性。

## 重新生成

```bash
R="${OMS_DEV_TOOLS:-$HOME/.local/share/oms-dev}/references"
/usr/bin/python3 test-vectors/psbt/extract.py $R/bips $R/seedsigner $R/shieldsigner
```

脚本先核对源文件 sha256，不符即退出；只用标准库，输出确定（两次生成逐字节一致）。BIP39 英文词表（`bip-0039/english.txt`，同样固定 sha256）只用来把 SeedSigner 夹具的助记词换成词序号。

## 预期从哪里来

- **上游预期原样保留**：每个 ShieldSigner 条目的 `upstream` 字段由脚本从 `VECTORS` 直接读出（`expect`、`reject_code`、`advisories`、金额）；SeedSigner 条目的 `upstream` 字段引用对应断言，脚本核对断言原文存在。
- **本项目预期**（`expected` 字段）按 `../../docs/04-接口与规范.md` 第 3.1 节换算，与上游不同处写在 `difference` 字段。主要差异：
  - 找零索引过远（TX-17）只警告不拒绝（`04` 第 3.1 节）。
  - 混有他人输入（XTRAS.MIXED_INPUT_TYPES）只签本钱包输入并警告（`04` 第 3.1 节）；全零指纹按他人指纹处理，不像 SeedSigner 那样补成本机指纹。
  - 收款链（`/0/*`）上的输出按对外付款展示并标明"本钱包地址"，不算找零（SeedSigner 把自转账计为找零）。
  - 单签按 04 第 3.4 节覆盖 BIP44/49/84/86；本组 SeedSigner/ShieldSigner 预期最初按 BIP84 P2WPKH 路径固定，其他类型由单签扩展与多签向量验证。PSBT v2 一律拒绝。
  - 不做时间锁、RBF、粉尘提示；对存在未受密码学认证输入金额的多输入 SegWit v0 交易（如 `NORMAL-4_multi_input`），发出 `unverified_input_amounts` 警告并与 `04` 第 3.1 节列出的其余三类警告共同展示；`nLockTime` 非零时在审核数据中展示。
- **SeedSigner 组合 PSBT**：SeedSigner 的测试在运行时把输出片段追加到只含输入的夹具上（`create_output`）。脚本按同样方式组合，把片段中的 PSBTv2 字段（`0x03` 金额、`0x04` 脚本）写入未签名交易后去掉；SeedSigner 用随机金额的地方固定为 1,000,000 sat 收款与 5,000 sat 手续费（费率低于 120 sat/vB 警告线），预期金额按其断言公式计算。
- **变形用例**（`mutations`）：上游在测试中现场修改夹具。这里只记录修改方式与上游结论，由 Rust 测试用 `bitcoin` 类型执行同样的修改。

## 拒绝原因与警告代码

`expected.reason` 与 `expected.warnings` 的取值和 `oms-core` 的 `TransactionRejection` / `Warning` 一一对应：`malformed`、`unsupported_version`、`v2_field_in_v0`、`missing_utxo`、`missing_full_prevtx`、`utxo_mismatch`、`amount_out_of_range`、`negative_fee`、`unsupported_sighash`、`path_outside_wallet`、`forged_claim`、`duplicate_claim`、`unexpected_script`、`nonzero_op_return`、`undisplayable_output`、`not_owned`、`conflicting_utxo_amounts`、`repeated_unverified_tx`；警告 `unverified_input_amounts`、`foreign_inputs`、`high_fee`、`high_fee_rate`、`change_index_far`。

## 取舍

- BIP174 的"Fails Signer checks"四例针对 P2PKH / P2SH / P2WSH 输入，只在该组来源中记录；这些脚本的签名规则由 04 第 3.4 节与多签向量单独覆盖。
- BIP143 取 Native P2WPKH 示例；P2SH-P2WPKH 由单签扩展向量覆盖，P2WSH 由多签向量覆盖。
- ShieldSigner 的多签向量、其余 v2 孪生向量与时间锁提示向量不适用，原因写在 `shieldsigner.json` 的 `not_applicable`。


## 受限多签向量

`multisig-core.json`（Bitcoin Core 31.1 禁网 regtest 和固定 Ian Coleman 0.5.6 bitcoinjs）与 `multisig-sparrow.json`（Sparrow 2.5.2 随包 Drongo 实际重新导出的带校验和文本、首个收款和找零地址）保存历史来源与结果。当前裁判期望版本从 `ci/toolchain.json` 的 `judges` 读取；`ci/regtest-multisig.py`、`test-vectors/psbt/signet-integration/generate-m6-multi.py`、`test-vectors/psbt/signet-integration/judge-m6-result.py` 以及单签 Core/Sparrow 入口在写出结果或启动节点前核对完整版本，并在节点运行时再次核对。版本门规范化末尾零，因此清单的 Core `31.1` 可匹配工具输出 `31.1.0`，但拒绝 `31.10`、`131.1`、rc/build 等混淆值。Ian Coleman 0.5.6 的固定来源与路径按 `../ian-coleman/sources.json`，不在本次同步中迁移。使用公开测试种子，不可用于资金。Core 向量用 `python3 ci/regtest-multisig.py` 生成并裁定，生成的交易随临时链变化。拒绝预期按 BIP174、BIP67 与 04 第 3.3 节，由 Rust 测试对这些公开向量作变形。Sparrow 提取入口为 `ci/sparrow-multisig/Oms70Sparrow.java`。版本门的定向检查不会把未运行的交易生成、签名、最终化或 Sparrow 实际裁判写成通过。
