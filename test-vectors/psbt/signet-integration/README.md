# Signet 桌面闭环验收夹具

> **读者**：复核 Signet 公开集成夹具的负责人与开发者

本组输入由 Sparrow 2.5.2 使用 `OMS Signet Integration` 的现有 1000 sat UTXO 构造。负责人已授权该钱包种子成为公开测试夹具，词序号只位于 `oms-signer-seed-testing`；此目录只保存公开账户、交易、签名与裁判记录。

## 来源与预期

- Sparrow 界面账户指纹 `64d6b690`，BIP84 路径 `m/84h/1h/0h`；账户 tpub 由 CLI 单元测试对照。
- 一个 1000 sat 输入，向本钱包收款索引 1 支付 600 sat，找零索引 0 收回 300 sat，手续费 100 sat，SIGHASH_ALL。
- 交易 ID `3910e719639eeb5eff85dc9ca397d0c9f702c4ddf17eee4c49a7c24cd86c148e`。
- Sparrow 原始导出 `sparrow-unsigned.psbt`；CLI 输出 `oms-signed.psbt` 只含签名。
- `core-combined.psbt` 是 Core 合并两者后的未最终化 PSBT，保留 partial_sigs；它才是单文件签名裁判的输入。Core 原始解码、分析与最终化返回在 `core-results.json`；`core-finalized.psbt` 仅作结果保存。
- 只读观察钱包合并后签名进度为 1，出现 View Final Transaction/Broadcast Transaction，最终交易含见证；该界面观察记在 `sparrow-results.json`，截图与界面记录按[测试与验收](../../../docs/development/测试与验收.md)不提交。未点击广播或观察钱包的 Sign。
- `sparrow-final.hex` 从该界面的最终交易原文提取，与 Core 的最终原始交易逐字节一致，实际体积 141 vB。`sparrow-results.json` 记录操作摘要与已提交文件的 SHA256。

## 复核

所有 cargo 命令先载入环境 `. ~/.config/oms-dev/env.sh`。

```sh
cargo run --locked -p oms-cli -- account --path m/84h/1h/0h --network signet --integration-test-seed
cargo run --locked -p oms-cli -- sign --psbt test-vectors/psbt/signet-integration/sparrow-unsigned.psbt --out /tmp/oms-integration-signed.psbt --network signet --integration-test-seed
```

在 Sparrow signet 观察钱包中先打开原始 PSBT，冻结待签交易，再用 Load Transaction 导入仅签名文件。Sparrow 应合并并自动最终化，不广播。Core 在隔离、禁用网络的临时 regtest 节点上离线执行 decodepsbt、combinepsbt、analyzepsbt、finalizepsbt、decoderawtransaction；不依赖该节点有 signet 链数据。Core JSON 中地址按节点网络显示为 bcrt，不影响原始交易、脚本及签名核对。

该 signet 文件未做联网 mempool 检查或广播；交易执行层裁判由 `ci/regtest-e2e.sh` 的独立挖矿、最终化和 testmempoolaccept 闭环覆盖。Sparrow 对本例显示 High Fee，core 按既定 25% / 120 sat/vB 阈值不警告，未为适配界面修改安全策略。

## M6 双输入人工联调夹具

`m6-two-input-unsigned.psbt` 是 2026-10-24 用 Bitcoin Core 31.1 在独立 regtest 临时数据目录构造的公开两输入 PSBT；账户来源是上方已由 Sparrow 观察的 `64d6b690`、`m/84h/1h/0h` tpub。Sparrow 账户快照为本目录的 `sparrow-observer.json`（原位于阶段 3 验收准备证据，SHA-256 `38bc31f83d12da27d5b1f288d9dd5ac94917ce7006df2d9008c5e6afa849e2dd`）。生成脚本为 `generate-m6-multi.py`，完整地址、路径、金额、输入、来源摘要和 Core 预分析记录在 `m6-two-input-core-results.json`。本次 PSBT 的 SHA-256 为 `d0ee6266c7c82157f6c30cf25294c168b8d84e55987246f7cb96d308847ab462`。

两笔输入分别为 receive/0 的 100000 sat 与 receive/1 的 200000 sat；输出为 receive/2 的 100000 sat、change/0 的 199582 sat，手续费 418 sat，费率约 2 sat/vB。未签名 PSBT 的 unsigned txid 为 `2341eae16c9604dd5c896ba6a369d055723df62a53e94527e56d4285fbdfd6e0`。输入 outpoint 来自一次性本地 regtest 挖矿交易，不属于 Signet；节点 `networkactive=false` 且连接数为 0。**不要广播该交易，也不要将这些输入描述成链上资金。**临时节点与挖矿钱包已在脚本退出时删除。

脚本的再生成方式：先载入既有开发环境，然后运行 `python3 test-vectors/psbt/signet-integration/generate-m6-multi.py --out /tmp/oms-m6`。它依赖已安装的 `bitcoind` / `bitcoin-cli`，使用 Core 内置功能，不添加项目依赖；新生成的 outpoint 与摘要会变化，应将新输出及其 Core JSON 一并审阅后再替换已归档向量。

[`m6-two-input-cli-signed.psbt`](m6-two-input-cli-signed.psbt) 是同一公开交易由 CLI 集成测试后端签名的对照文件（SHA-256 `417148d0d2de76ff6d4cb9897d2955e191f42eac22222520c84fe0745360c74d`）。要用 Bitcoin Core 离线复核合并与最终化，可运行下方的[裁判脚本](judge-m6-result.py)，将 `--signed` 指向 `test-vectors/psbt/signet-integration/m6-two-input-cli-signed.psbt`，并用 `--out` 将结果另存到 `build/`。该文件仅供软件预检，不能证明卡片签名或手机光学往返成功。

用于 M6 时，在 Sparrow 中通过 **File → Open Transaction** 打开此 PSBT，检查接收索引 2、找零索引 0 与金额，使用 Sparrow 的 PSBT UR/BBQr 播放给手机；手机签名完成后，用 Sparrow 扫描手机返回的 `crypto-psbt` 并另存结果文件。该夹具只测试账户归属、双路径签名、二维码传输和 Core 最终化；Sparrow/Core 均不得广播或查询网络。保存 Sparrow 返回文件后，以本地 Bitcoin Core 31.1 的禁网裁判脚本比较交易主体并最终化：

```sh
python3 test-vectors/psbt/signet-integration/judge-m6-result.py \
  --unsigned test-vectors/psbt/signet-integration/m6-two-input-unsigned.psbt \
  --signed /path/to/card-multi-1.psbt \
  --out /path/to/card-multi-1-core.json
```

脚本仅使用 Bitcoin Core，不联网、不执行 mempool 检查或广播；要求 Core 31.1 比较原/签交易主体相同、逐输入存在部分或最终签名、`finalizepsbt` 成功且 txid 保持 `2341eae16c9604dd5c896ba6a369d055723df62a53e94527e56d4285fbdfd6e0`。实际手机扫描及 Sparrow 显示仍待 M6，不由夹具生成结果替代。
