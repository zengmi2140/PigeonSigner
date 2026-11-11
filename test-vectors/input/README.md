# 内置键盘的公开输入预期

> **读者**：实现与验证 Android 秘密输入边界的人

来源、固定 commit、文件摘要和二进制格式以 `sources.json` 为准；修改来源或预期前按 [05 第 2.1 节](../../docs/05-开发方法与验收原则.md#21-ai-审批与-ai-操作裁判)审批。

- 产品资源 `app-android/src/main/assets/bip39-english.txt` 是规范原始英文词表，随附 MIT 许可。它是全部 2048 个公开词，不是某个测试助记词的词序列。
- `utf8.bin` 由项目外的 CPython 内置 UTF-8 编码器产生，覆盖标量的 1–4 字节边界、NUL、重音的组合/分解原始输入。它只裁定传输字节，不裁定种子派生或 NFKD 规范化。
- 产品输入缓冲只接收整数码点、保留可清零字节，规范化仍由 Rust 负责。

复核二进制预期：

```bash
python3 test-vectors/input/generate.py
```

该脚本先与批准摘要比对，再写回同样的公开字节。修改预期必须先走项目审批，不能从 OMS 输出反推预期。

`seed-ui.json` / `seed-ui.bin` 按 A-024 记录 7 组公开导入向量，包括 12/24 词、空/ASCII passphrase、Unicode 组合/分解与混合标量。`generate-seed-ui.py` 使用[既有词表来源清单](sources.json)记录的固定 python-mnemonic 身份，以及 [Ian Coleman 固定来源清单](../ian-coleman/sources.json) 所指 0.5.6 离线文件中的 bitcoinjs 模块，独立生成指纹和主网 BIP84 账户 0 收款地址 0；与官方 BIP39 根键、BIP84 地址交叉断言。该操作是外部库裁判，未操作浏览器 UI；它复现固定公开预期，不把当前 `ci/toolchain.json` 政策值当作历史来源身份。

二进制格式依次为 BE u32 案例数；每例 BE u32 词数、BE u16 词序号；BE u32 码点数、BE u32 码点；案例名、指纹、地址各为 BE u16 长度加 ASCII 字节。只放进独立测试 APK。

```bash
python3 test-vectors/input/generate-seed-ui.py
```

`foreground-lifecycle.json` 把 [02 第 4 节](../../docs/02-威胁模型与安全边界.md) 的前台条件整理成人工验收对照矩阵：受保护阶段、结束事件与保留事件。它不含预期值，也没有自动化测试读取；设备验收须另行记录实际结果。
