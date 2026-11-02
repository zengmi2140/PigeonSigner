# 公开测试向量与来源

> **读者**：实现、回归测试与外部裁判执行者。

这里保存公开测试合同、固定来源和历史裁判结果。预期值来自规范或项目外工具，修改按 [05 第 2.1 节](../docs/05-开发方法与验收原则.md#21-ai-审批与-ai-操作裁判)审批；任何测试密钥、词序号或二维码都不得用于真实资产。

| 目录 | 身份 | 入口 |
| --- | --- | --- |
| bip/ | 现役 BIP32/39/84 官方派生合同及提取工具 | [说明](bip/README.md) |
| psbt/ | 现役解析、拒绝、金额、签名与来源合同 | [说明](psbt/README.md) |
| psbt/signet-integration/ | 公开集成夹具、M6 准备材料与结果裁判；按 A-047 区分种子/卡片钱包 | [说明](psbt/signet-integration/README.md) |
| qr/ | 正式产品二维码、账户与地址查找合同，含 SeedSigner PSBT 与账户外部样例 | [说明](qr/README.md) |
| seedqr/ | SeedQR / CompactSeedQR 正反向合同及生成器 | [说明](seedqr/README.md) |
| input/ | 内置键盘、UTF-8 与种子输入公开预期 | [说明](input/README.md) |
| seedqr-images/ | 正式 seed 测试与 AndroidTest 使用的公开亮度帧 | [说明](seedqr-images/README.md) |
| satochip/ | 固定协议来源、合成密码学响应与 Android 行为合同 | [说明](satochip/README.md) |
| ian-coleman/ | 桌面派生的独立工具比对与采集脚本 | [说明](ian-coleman/README.md) |

原阶段 0.5 的 preparation/ 已按 A-088 拆分：仍被测试或来源清单引用的文件移入 qr/、seedqr/ 与 psbt/signature-behavior/，字节不变；其余历史结果移到 `archive` 分支，路径对照见[证据索引](../docs/reports/archive/证据索引.md#主干第二次移出a-088)。

生成器和裁判脚本按各目录说明运行；重生成可能覆盖向量，需要先走审批和摘要核对。本批只增加总索引、修复文档路径，不改变任何向量、来源 JSON、图像、二进制或生成脚本字节。索引存在不代表物理扫码、真卡或外部裁判已经通过。
