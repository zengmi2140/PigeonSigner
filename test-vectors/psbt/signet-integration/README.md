# Signet 桌面闭环验收夹具

> **读者**：复核阶段 2.9 的负责人及 Agent

本组输入由 Sparrow 2.5.2 使用 `OMS Signet Integration` 的现有 1000 sat UTXO 构造。负责人已授权该钱包种子成为公开测试夹具，词序号只位于 `oms-signer-seed-testing`，审批 A-014；此目录只保存公开账户、交易、签名与裁判记录。

## 来源与预期

- Sparrow 界面账户指纹 `64d6b690`，BIP84 路径 `m/84h/1h/0h`；账户 tpub 由 CLI 单元测试对照。
- 一个 1000 sat 输入，向本钱包收款索引 1 支付 600 sat，找零索引 0 收回 300 sat，手续费 100 sat，SIGHASH_ALL。
- 交易 ID `3910e719639eeb5eff85dc9ca397d0c9f702c4ddf17eee4c49a7c24cd86c148e`。
- Sparrow 原始导出 `sparrow-unsigned.psbt`；CLI 输出 `oms-signed.psbt` 只含签名。`cli-review.txt` 是实际 CLI 审核输出。
- `core-combined.psbt` 是 Core 合并两者后的未最终化 PSBT，保留 partial_sigs；它才是单文件签名裁判的输入。Core 原始解码、分析与最终化返回在 `core-results.json`；`core-finalized.psbt` 仅作结果保存。
- `sparrow-finalized-ax.txt`、`sparrow-finalized.png` 记录只读观察钱包合并后签名进度为 1、出现 View Final Transaction/Broadcast Transaction，以及最终交易含见证。未点击广播或观察钱包的 Sign。
- `sparrow-final.hex` 从该界面的最终交易原文提取，与 Core 的最终原始交易逐字节一致，实际体积 141 vB。`sparrow-results.json` 记录操作摘要与证据 SHA256。

## 复核

所有 cargo 命令先载入环境 `. ~/.config/oms-dev/env.sh`。

```sh
cargo run --locked -p oms-cli -- account --path m/84h/1h/0h --network signet --integration-test-seed
cargo run --locked -p oms-cli -- sign --psbt test-vectors/psbt/signet-integration/sparrow-unsigned.psbt --out /tmp/oms-integration-signed.psbt --network signet --integration-test-seed
```

在 Sparrow signet 观察钱包中先打开原始 PSBT，冻结待签交易，再用 Load Transaction 导入仅签名文件。Sparrow 应合并并自动最终化，不广播。Core 在隔离、禁用网络的临时 regtest 节点上离线执行 decodepsbt、combinepsbt、analyzepsbt、finalizepsbt、decoderawtransaction；不依赖该节点有 signet 链数据。Core JSON 中地址按节点网络显示为 bcrt，不影响原始交易、脚本及签名核对。

该 signet 文件未做联网 mempool 检查或广播；交易执行层裁判由 `ci/regtest-e2e.sh` 的独立挖矿、最终化和 testmempoolaccept 闭环覆盖。Sparrow 对本例显示 High Fee，core 按既定 25% / 120 sat/vB 阈值不警告，未为适配界面修改安全策略。
