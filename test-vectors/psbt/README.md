# PSBT 测试向量

> 读者：实现与审查 `oms-core` PSBT 解析、交易安全规则与签名合并的人

审批见 `../../docs/reports/审批记录.md` A-012。全部是公开测试数据，不得往这些密钥打币。SeedSigner 与 ShieldSigner 数据的许可证见仓库根目录 `THIRD_PARTY_NOTICES.md`。

## 来源

| 文件 | 来源 | 固定版本 |
| --- | --- | --- |
| `bip174.json` | bitcoin/bips `bip-0174.mediawiki` "Test Vectors"：20 个非法、10 个合法、4 个签名器检查、13 个角色流程 PSBT | commit `c0c5aea4`，文件 sha256 `f2a8e1a9…d410` |
| `bip143.json` | bitcoin/bips `bip-0143.mediawiki` "Native P2WPKH" 示例：未签名交易、第 2 个输入的脚本与金额、sigHash、签名与公钥 | commit `c0c5aea4`，文件 sha256 `62bc7135…ebec` |
| `seedsigner.json` | SeedSigner `tests/psbt_testing_util.py` 的夹具与 `tests/test_psbt_parser.py` 的断言（金额、手续费、找零、输入金额核验、高费用阈值表） | commit `e92c4ea6`，两个文件的 sha256 见 JSON |
| `shieldsigner.json` | ShieldSigner `tests/psbt_suite_util.py` 的 `VECTORS` 预期表与 `tests/data/psbt_test_suite/`（psbt_faker 语料）中选出的 72 个文件 | commit `9cd8d6f0`，`psbt_suite_util.py` sha256 `d70ec116…2309`，每个 PSBT 文件的 sha256 写在对应条目 |

阶段 0.5 已批准的签名行为文件（`signature-behavior/`，含负责人确认的用例说明与 Sparrow/Core 原始结果）直接引用，不复制：高 S 归一化分支用 `equivalent-high-s.psbt` 与 `original-low-s.psbt` 触发。

## 重新生成

```bash
R="${OMS_DEV_TOOLS:-$HOME/.local/share/oms-dev}/references"
/usr/bin/python3 test-vectors/psbt/extract.py $R/bips $R/seedsigner $R/shieldsigner
```

脚本先核对源文件 sha256，不符即退出；只用标准库，输出确定（两次生成逐字节一致）。BIP39 英文词表（`bip-0039/english.txt`，同样固定 sha256）只用来把 SeedSigner 夹具的助记词换成词序号。

## 预期从哪里来

- **上游预期原样保留**：每个 ShieldSigner 条目的 `upstream` 字段由脚本从 `VECTORS` 直接读出（`expect`、`reject_code`、`advisories`、金额）；SeedSigner 条目的 `upstream` 字段引用对应断言，脚本核对断言原文存在。
- **本项目预期**（`expected` 字段）按 `../../docs/04-接口与规范.md` 第 3.1 节换算，与上游不同处写在 `difference` 字段。主要差异：
  - 找零索引过远（TX-17）只警告不拒绝（A-010）。
  - 混有他人输入（XTRAS.MIXED_INPUT_TYPES）只签本钱包输入并警告（A-010）；全零指纹按他人指纹处理，不像 SeedSigner 那样补成本机指纹。
  - 收款链（`/0/*`）上的输出按对外付款展示并标明"本钱包地址"，不算找零（SeedSigner 把自转账计为找零）。
  - 第一版只签当前钱包 BIP84 账户的 P2WPKH 输入，taproot 派生映射与本钱包无关，忽略；P2SH-P2WPKH、P2PKH 输入与 PSBT v2 一律拒绝。
  - 不做时间锁、RBF、粉尘、"未核验输入金额"提示，只有 `04` 第 3.1 节列出的三类警告；`nLockTime` 非零时在审核数据中展示。
- **SeedSigner 组合 PSBT**：SeedSigner 的测试在运行时把输出片段追加到只含输入的夹具上（`create_output`）。脚本按同样方式组合，把片段中的 PSBTv2 字段（`0x03` 金额、`0x04` 脚本）写入未签名交易后去掉；SeedSigner 用随机金额的地方固定为 1,000,000 sat 收款与 5,000 sat 手续费（费率低于 120 sat/vB 警告线），预期金额按其断言公式计算。
- **变形用例**（`mutations`）：上游在测试中现场修改夹具。这里只记录修改方式与上游结论，由 Rust 测试用 `bitcoin` 类型执行同样的修改。

## 拒绝原因与警告代码

`expected.reason` 与 `expected.warnings` 的取值和 `oms-core` 的 `TransactionRejection` / `Warning` 一一对应：`malformed`、`unsupported_version`、`v2_field_in_v0`、`missing_utxo`、`utxo_mismatch`、`amount_out_of_range`、`negative_fee`、`unsupported_sighash`、`path_outside_wallet`、`forged_claim`、`duplicate_claim`、`unexpected_script`、`nonzero_op_return`、`undisplayable_output`、`not_owned`；警告 `foreign_inputs`、`high_fee`、`high_fee_rate`、`change_index_far`。

## 取舍

- BIP174 的"Fails Signer checks"四例针对 P2PKH / P2SH / P2WSH 输入，第一版不签这些类型，只记录不测试。
- BIP143 只取 Native P2WPKH 示例；P2SH-P2WPKH 与 P2WSH 示例不适用。
- ShieldSigner 的多签向量、其余 v2 孪生向量与时间锁提示向量不适用，原因写在 `shieldsigner.json` 的 `not_applicable`。


## 受限多签

A-125 向量包括 `multisig-core.json`（Bitcoin Core 31.1 禁网 regtest 和固定 Ian Coleman 0.5.6 bitcoinjs）与 `multisig-sparrow.json`（Sparrow 2.5.2 随包 Drongo 实际重新导出的带校验和文本、首个收款和找零地址）。这些数字是历史来源与结果记录事实，当前裁判期望版本从 `ci/toolchain.json` 的 `judges` 读取；`ci/regtest-multisig.py`、`test-vectors/psbt/signet-integration/generate-m6-multi.py`、`test-vectors/psbt/signet-integration/judge-m6-result.py` 以及单签 Core/Sparrow 入口在写出结果或启动节点前核对完整版本，并在节点运行时再次核对。版本门规范化末尾零，因此清单的 Core `31.1` 可匹配工具输出 `31.1.0`，但拒绝 `31.10`、`131.1`、rc/build 等混淆值。Ian Coleman 0.5.6 的固定来源与路径仍按原有约定，不在本次同步中迁移。使用公开测试种子，不可用于资金。Core 向量用 `python3 ci/regtest-multisig.py` 生成并裁定，生成的交易随临时链变化。拒绝预期按 BIP174、BIP67 与 04 第 3.3 节，由 Rust 测试对这些公开向量作变形。Sparrow 提取入口为 `ci/sparrow-multisig/Oms70Sparrow.java`。版本门的定向检查不会把未运行的交易生成、签名、最终化或 Sparrow 实际裁判写成通过。
