# BIP32 / BIP39 / BIP84 官方测试向量

> 读者：实现与审查 `oms-card-provisioning`、`oms-core` 派生逻辑的人

全部是公开向量，不得往这些密钥打币。修改来源或预期前按 [05 第 2.1 节](../../docs/05-开发方法与验收原则.md#21-依赖与测试向量的来源审批)审批。

## 来源

| 文件 | 来源 | 固定版本 |
| --- | --- | --- |
| `bip32.json` | bitcoin/bips `bip-0032.mediawiki` 测试向量 1–4 | commit `c0c5aea4`，文件 sha256 `e5e00a82…f11f` |
| `bip39.json` | trezor/python-mnemonic `vectors.json` 英文部分（BIP39 "Test vectors" 一节指向此文件），passphrase 均为 `TREZOR` | commit `b57a5ad7`，文件 sha256 `fa3b937b…7993` |
| `bip84.json` | bitcoin/bips `bip-0084.mediawiki` 测试向量 | commit `c0c5aea4`，文件 sha256 `1900feec…e627` |
| `bip86.json` | bitcoin/bips `bip-0086.mediawiki` 测试向量（internal key、output key、bech32m 地址） | commit `c0c5aea4`，文件 sha256 `d8d01dee…f5b0` |

完整 commit 与摘要写在各 JSON 的 `source_commit`、`source_sha256` 字段和 `extract.py` 中。

## 重新生成

在仓库根目录运行。将 `BIPS_DIR` 和 `MNEMONIC_DIR` 分别设为固定版本的 bips 和 python-mnemonic 仓库根目录。示例将结果写入 `build/`，省略第三个参数会覆盖本目录中的向量。

```bash
mkdir -p build/bip &&
/usr/bin/python3 test-vectors/bip/extract.py "${BIPS_DIR:?请设置 BIPS_DIR}" "${MNEMONIC_DIR:?请设置 MNEMONIC_DIR}" build/bip
```

脚本先核对源文件 sha256，不符即退出；只用标准库，输出确定。

## 取舍

M7 的 `m7-bip39.json` 由 `generate-m7.py` 从已固定的官方英文向量和官方词表生成，覆盖 12 / 24 词、`TREZOR` 和同义 NFC/NFKD 非 ASCII passphrase。非 ASCII 种子同时以固定版本 python-mnemonic 与 Python 标准库 NFKD + PBKDF2 交叉计算。运行 `python3 test-vectors/bip/generate-m7.py [输出文件]`；本组公开向量绝不可用于真实钱包，修改须按 05 第 2.1 节审批。

`card-entropy-mix.json` 固定[卡片公共接口第 3.2 节](../../docs/protocols/卡片公共接口.md#32-熵混合与生成入口)的手机 + 卡熵混合：`SHA-256(域标签 ‖ phone32 ‖ card32)` 由 CPython hashlib 计算，24 词与种子由[既有词表来源清单](../input/sources.json)所指的固定 python-mnemonic 和 CPython PBKDF2 计算，每组再经 [Ian Coleman 固定来源清单](../ian-coleman/sources.json) 所指的离线 bundle（`../ian-coleman/card-entropy-oracle.cjs`）核对词、种子与 Signet `m/84h/1h/0h` 账户。输入为全零、全 `0xFF`、递增、交换顺序、标签派生样本，以及固定卡输入换手机输入、零卡输入和相同双输入重复等边界。它不证明卡内随机性。复现需 Node 与 `OMS_DEV_TOOLS` 下的固定工具：`python3 test-vectors/bip/generate-card-entropy-mix.py [输出文件]`。该历史生成器只核对固定来源，不调用当前 `toolchain.json` 政策门。

- BIP32 测试向量 5 是非法的序列化扩展密钥，用于测试解析器。本项目从不从外部解析扩展密钥（`04` 第 3.3 节），不适用。
- BIP39 的 18 词向量放在 `negative`：第一版只支持 12 与 24 词（`04` 第 3 节第 9 条），应被拒绝。
- BIP84 页面已把私钥打码，只取公开的 zpub、公钥与地址。

## 单签扩展

`single-sig-sources.json` 固定 BIP44/49/86 来源和摘要；`../psbt/bip341.json` 是同一固定 BIPs commit 的官方钱包测试向量。四类主网/Signet 账户、非零账户、双链地址由 [Ian Coleman 固定来源清单](../ian-coleman/sources.json) 所指的 bitcoinjs 与 Core 独立生成及核对；Core 期望版本按 `ci/toolchain.json` 的 `judges.bitcoin_core` 读取，相关入口在启动节点前和运行时都会核对完整版本，并记录实际版本。历史结果中的 Core `31.1` 以及 Ian Coleman `0.5.6` 仍是来源记录事实，固定来源清单不随当前政策改写；版本门检查不单独构成地址或交易裁判通过。生成与核对入口是 `ci/regtest-single-sig.py`（禁网 Core）与 `ci/prepare-qr-fixtures.py` 的打包摘要校验。全部为公开测试钱包。
