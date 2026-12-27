# Pigeon Signer：二维码与数据交换

> **读者**：实现和审查二维码扫码、动态分帧编码、账户／多签／PSBT 数据交换的开发者、Agent 与审计方。

本文规定外部数据格式、二维码编码与扫描资源上限。交易验证与钱包策略见 [04 接口与规范](../04-interfaces.md)，秘密输入与禁止扫描种子二维码的安全边界见 [02](../02-threat-model.md)。

## 1. 外部格式约定

| 格式 | 要求 | 规范 / 基准 |
| --- | --- | --- |
| PSBT | v0（BIP174）；ECDSA 输出 `partial_sigs` 为 DER + `0x01`（SIGHASH_ALL），low-S；BIP86 输出 `tap_key_sig` 为 64 字节 DEFAULT 或附 `0x01` 的 65 字节 ALL | BIP174 官方测试向量 |
| 测试网络 | Signet（产品测试网络）。自动化闭环另用 regtest（见[测试与验收](../development/testing.md)）；regtest 只出现在 `oms-cli` 与测试中，App 不提供 | — |

## 2. 二维码格式

在既有 SeedSigner 基础子集范围内，本项目扫码与显示格式与固定的 SeedSigner commit `e92c4ea60d36dec8a2dec978bac1100e3dbe5892`（来源与摘要见 [PSBT](../../../test-vectors/psbt/README.md)和[二维码向量](../../../test-vectors/qr/README.md)）保持一致，以其 `models/decode_qr.py`、`models/encode_qr.py` 与 `views/psbt_views.py` 为基线，并按 BIP129 / BCR-2020-010 扩展以支持 BlueWallet / Nunchuk 互通：

| 用途 | 方向 | 格式 | 规范 / 基准 |
| --- | --- | --- | --- |
| 待签 PSBT | 扫描 | UR `crypto-psbt` 或 `bytes`（动态喷泉码或单帧；`unwrap_cbor` 字节串兼容原始 `psbt\xff` 与 Base64 `cHNidP...`）；BBQr（文件类型 `P`，编码 `2` / `H` / `Z`）；Specter `pMofN` 分帧 base64；单帧 base64；单帧 Base43（Electrum）。按首帧识别类型，重组中途类型或 UR 类型改变即中止 | BCR-2020-005 / 006；BBQr 规范；SeedSigner 测试向量 |
| 已签 PSBT | 显示 | UR `crypto-psbt`，大写，动态喷泉码。单签保留未签名交易与已验证的签名字段。多签保留原 PSBT 并写入本方已验证的部分签名，由观察钱包合并 | BCR-2020-006；Sparrow 实测 |
| 账户导出 | 显示 | 默认单帧静态文本 `[指纹/派生路径]xpub`（不做 SLIP-132 前缀转换），备用 UR `crypto-account`（按当前类型输出 `pkh`、`sh(wpkh)`、`wpkh`、`tr` 或对应 `sh(cosigner)`/`sh(wsh(cosigner))`/`wsh(cosigner)` 单方输出描述，测试网带 `use_info`） | BCR-2020-015；Sparrow 实测 |
| 多签配置 | 扫描 | 单帧 ASCII 文本、UR `bytes` 分片封装或结构化 UR `crypto-output`（支持 [04 第 3.3 节](../04-interfaces.md#33-当前钱包)约束的带校验和原始描述符、BIP129 BSMS 1.0 四行配置与 BCR-2020-010 输出描述符 CBOR 树）；按[第 3 节](#3-扫描边界与资源预算)实施扫码资源上限 | BIP129；BCR-2020-010；Sparrow / Core |
| 通用扫码识别 | 扫描 | `oms-core::UniversalScanner` 与 FFI `QrSession::new_universal` 共用统一预算识别单帧/多帧 PSBT、主网/`Signet` 地址及 BIP21 URI（拒收 Regtest）及自动认网多签配置（`inspect_multisig_auto` / `inspect_multisig_any_network`） | BIP174；BIP21；BIP129 |
| 收款地址核验 | 扫描 | 单帧地址文本或 `bitcoin:` URI。专用地址入口将解码字节交给 Rust 解析，页面只接收规范化地址或固定错误提示。URI 查询参数和无效扫码原文均不进入页面状态。格式有效但未匹配时，可显示地址供用户比对。 | BIP21 |
| 已签交易帧密度 | 显示 | 低 / 中 / 高三档，UR 分片长度分别为 10 / 30 / 120 字节 | SeedSigner `encode_qr.py` |

当前不实现 SeedSigner 中与当前功能无关的格式：设置二维码、消息签名、Specter 旧版 xpub 分帧、SeedQR / CompactSeedQR（手机相机永不扫描种子二维码）。

## 3. 扫描边界与资源预算

一次扫描针对一个来源，首帧锁定格式。消息身份、头部或已收同序号分片内容冲突时中止；换交易必须重新开始并清空缓存。UR 按消息身份检查；BBQr/Specter 不包含消息唯一标识，无法保证识别所有同头、异源且片号不重叠的混帧。不得把头部相同当作同一交易的证明。重组载荷须冻结并经 core 审核及用户确认；扫码说明与测试记录如实呈现协议限制。

| 资源 | 上限 |
| --- | --- |
| 单帧公开文本，按 UTF-8 字节数 | 16 KiB |
| 完整公开载荷、BBQr 解压输出 | 4 MiB |
| Specter 分片数 | 4096 |
| BBQr 分片数 | 1295（两位 base36） |
| 累计缓存的编码分片 | 8 MiB |
| UR 原始分片数、去重帧记录数 | 各 4096 |
| 无新增进度时限 | 60 秒 |
| 单次扫描总时限 | 5 分钟 |

core 管理预算与时间，并将限制传给 codec。codec 在库调用、分配、缓存和解压之前及过程中执行限制；UR 在交给 Hummingbird 前检查声明长度、分片数与单片长度，不能等库分配后才检查最终结果。重复帧不刷新无进度计时。超限、超时或冲突时停止接收并允许重开，旧扫描代次的回调不能进入新缓存。资源上限不等于光学支持承诺，稳定范围由实测结果给出。

## 4. 动态出码参数

账户 UR 固定每片 30 字节、间隔 250 ms。已签交易默认中档、标准速度，可选慢速（500 ms）、标准（250 ms）或快速（150 ms），支持暂停和继续。切换密度时重建编码器。显示保留完整静区并按整数像素缩放；码面尺寸、边距与控件布局见 [UI 设计规范](../design/ui-guidelines.md#8-比特币与硬件卡交互)。

## 5. 参考

1. [Blockchain Commons UR 规范（BCR-2020-005）](https://github.com/BlockchainCommons/Research/blob/master/papers/bcr-2020-005-ur.md)
2. [SeedQR 规范](https://github.com/SeedSigner/seedsigner/blob/dev/docs/seed_qr/README.md) / [ShieldSigner 的 QR 格式说明](https://3rditeration.github.io/seedsigner/qr_formats.html)
