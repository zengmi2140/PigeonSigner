# BIP32 / BIP39 / BIP84 官方测试向量

> 读者：实现与审查 `oms-signer-seed`、`oms-core` 派生逻辑的人

审批见 `../../docs/reports/审批记录.md` A-008。全部是公开向量，不得往这些密钥打币。

## 来源

| 文件 | 来源 | 固定版本 |
| --- | --- | --- |
| `bip32.json` | bitcoin/bips `bip-0032.mediawiki` 测试向量 1–4 | commit `c0c5aea4`，文件 sha256 `e5e00a82…f11f` |
| `bip39.json` | trezor/python-mnemonic `vectors.json` 英文部分（BIP39 "Test vectors" 一节指向此文件），passphrase 均为 `TREZOR` | commit `b57a5ad7`，文件 sha256 `fa3b937b…7993` |
| `bip84.json` | bitcoin/bips `bip-0084.mediawiki` 测试向量 | commit `c0c5aea4`，文件 sha256 `1900feec…e627` |

完整 commit 与摘要写在各 JSON 的 `source_commit`、`source_sha256` 字段和 `extract.py` 中。

## 重新生成

```bash
/usr/bin/python3 test-vectors/bip/extract.py <bips-checkout> <python-mnemonic-checkout>
```

脚本先核对源文件 sha256，不符即退出；只用标准库，输出确定。

## 取舍

M7 的 `m7-bip39.json` 由 `generate-m7.py` 从已固定的官方英文向量和官方词表生成，覆盖 12 / 24 词、`TREZOR` 和同义 NFC/NFKD 非 ASCII passphrase。非 ASCII 种子同时以固定版本 python-mnemonic 与 Python 标准库 NFKD + PBKDF2 交叉计算。运行 `python3 test-vectors/bip/generate-m7.py [输出文件]`；本组公开向量绝不可用于真实钱包。审批见 A-068。

`card-entropy-mix.json`（A-107）固定 04 第 5.9.5 节的手机 + 卡熵混合：`SHA-256(域标签 ‖ phone32 ‖ card32)` 由 CPython hashlib 计算，24 词与种子由固定 python-mnemonic 和 CPython PBKDF2 计算，每组再经固定摘要 Ian Coleman 离线 bundle（`../ian-coleman/card-entropy-oracle.cjs`）核对词、种子与 Signet `m/84h/1h/0h` 账户。输入为全零、全 `0xFF`、递增、交换顺序、标签派生样本，以及固定卡输入换手机输入、零卡输入和相同双输入重复等边界。它不证明卡内随机性。复现需 Node 与 `OMS_DEV_TOOLS` 下的固定工具：`python3 test-vectors/bip/generate-card-entropy-mix.py [输出文件]`。

- BIP32 测试向量 5 是非法的序列化扩展密钥，用于测试解析器。本项目从不从外部解析扩展密钥（`04` 第 3.3 节），不适用。
- BIP39 的 18 词向量放在 `negative`：第一版只支持 12 与 24 词（`04` 第 3 节第 9 条），应被拒绝。
- BIP84 页面已把私钥打码，只取公开的 zpub、公钥与地址。

## 单签扩展

`single-sig-sources.json` 固定 BIP44/49/86 来源和摘要；`../psbt/bip341.json` 是同一固定 BIPs commit 的官方钱包测试向量。A-120 批准。四类主网/Signet 账户、非零账户、双链地址由固定 Ian Coleman bitcoinjs 与 Core 31.1 独立生成及核对，开发入口与报告见单签扩展报告。全部为公开测试钱包。
