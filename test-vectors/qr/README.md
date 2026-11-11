# 正式产品二维码测试合同

> **读者**：维护二维码、相机、FFI 与生命周期测试的人

`[QR 来源清单](sources.json)` 固定既有外部夹具的路径、文件摘要与案例标识。文件相对 `test-vectors/`；直接引用原文件的 `frames`、`expected_psbt_base64`、`expected_sha256` 等字段，不复制大载荷，也不以 OMS 重组输出生成预期。SeedSigner 的固定来源身份和许可证保留在该清单及原目录。`ci/prepare-qr-fixtures.py` 的准备入口逐条核对 `sources.json` 的全部七个本地 `path` 与 `sha256`，同时拒绝绝对路径、越界路径、缺失文件、重复规范化路径和错误摘要。

| 测试组 | 正向预期 | 反向/边界预期 |
| --- | --- | --- |
| 单帧 base64、Base43 | psbt-cases 原始字节与摘要一致 | 非法字符、截断、非 PSBT、超限拒绝 |
| Specter | 原夹具乱序、重复仍得到相同原始字节 | 索引/片数非法、同序号内容冲突、换格式中止 |
| UR crypto-psbt | 外部夹具乱序、重复仍得到原始载荷 | 非 PSBT 类型、身份切换、长度/片数声明超限在库分配前拒绝 |
| BBQr 2/H/Z | 原始字节一致；P2WSH 仅验证传输 | 头、编码、片号冲突，坏压缩流、尾随压缩数据、解压超限拒绝 |
| 账户导出 | account-case / account-ur-frames 验证既有传输兼容；native-accounts 验证真实测试种子四账户及 24 个地址 | 错网络、错索引、错误地址不匹配 |
| 地址查找 | address-lookup 由 [Ian Coleman 固定来源清单](../ian-coleman/sources.json) 所指的 bitcoinjs 与 [input 词表来源清单](../input/sources.json) 所指的 python-mnemonic 生成：signet 账户 0 收款、找零链索引 0、17、150、199 及 `bitcoin:` URI、全大写地址返回链、索引与完整路径 | 索引 200、其他账户、其他网络的地址报未找到；非地址文本拒绝 |
| 三类 SeedQR | seedqr-cases 的外部词序号预期只在 Rust 测试读取 | 错校验和、非种子、多码、尺寸不匹配拒绝 |
| 播放密度 | 实际片长不超 10/30/120，公开文本能被独立 ZXing-C++ 读回 | 切密度/暂停/后台释放旧编码器，不裁静区 |
| 大容量光学 | 4710、8303 字节 BBQr 原字节一致，两份夹具各三档 UR 独立保存一致 | 保留每次失败/重试及实际条件，不由小容量外推 |

## 准备与打包

运行 `python3 ci/prepare-qr-fixtures.py` 时，PSBT 夹具固定按 `qr/psbt-cases.json` 与 `qr/psbt-additional-cases.json` 两个声明文件读取，不依赖 `sources.json` 的条目顺序；账户与 `native-accounts` 输出同样只能从已声明且摘要匹配的本地来源读取。BIP84、SeedQR 只作来源核验，不进入 QR 输出；Gradle 的 `prepareQrFixtures` 另将它们以及单签账户和来源文件声明为输入，以便这些公开夹具变化时失效缓存。该入口的打包字节回归不等于 Android、Core、Sparrow、手机相机或光学互通验收通过。

资源与生命周期预期来自获准规范，不依赖实现推导：

账户与地址生成器各自读取 `OMS_DEV_TOOLS`；未设置时保留脚本原有的 `~/.local/share/oms-dev` fallback。它们只按上述固定来源清单校验历史公开预期，不由 helper 统一工具根，也不把当前 `ci/toolchain.json` 的政策值改写成历史向量；Core 当前版本门由实际 Core 检查入口另行核对。

地址查找向量由 `test-vectors/qr/generate-address-lookup.py` 重新生成：脚本在离线 Node VM 中调用固定 Ian Coleman bundle（`address-lookup-oracle.cjs`）与固定词表来源，写出 `address-lookup.json`；`crates/oms-core/tests/wallet.rs` 读取该文件。

- `04` 第 4.2 节每项大小/片数限制覆盖“恰好上限”和“上限加一”；压缩预算同时检查压缩输入和解压输出；重复帧不增加进度、不无限增长缓存。
- 使用注入的单调时间覆盖无进度 59999/60000 ms、扫描总时长 299999/300000 ms；到期即停止并允许重开；旧扫描回调不得进入新代次。
- `02` 第 4 节覆盖后台 29999/30000 ms、旋转、锁屏、后台签名撤权、短时返回重新授权、进程重建回未导入态。实际设备退出还需 PID 证据。
- 同头且片号不重叠的 BBQr/Specter 异源分片不具有可判别身份；测试必须呈现此协议限制，不写“所有混帧均可识别”的错误预期。
- 秘密缓冲的清零与错误脱敏使用现有 Rust 自有类型合同；Kotlin 对真实传入数组在成功、异常与取消后断言填零，不从运行截图或最终指纹反推擦除成立。

向量索引本身只证明来源可复查。格式测试、真机相机与 Sparrow/Core 结果须在对应任务实际运行后登记；当前未据此宣布产品通过。

账户预期只来自公开种子与固定来源工具：旧观察钱包的指纹标注不能替代实际种子的派生预期。独立公开账户向量可用 `generate-native-accounts.py` 重生，用 `check-native-core.py` 在隔离禁网 Core 中交叉核对；该脚本从 `ci/toolchain.json` 的 `judges.bitcoin_core` 读取期望版本，在启动节点前及节点运行时核对，结果仍记录实际版本；运行前加载本地工具链环境。版本门检查不单独构成地址或交易裁判通过。
