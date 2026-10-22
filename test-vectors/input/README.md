# 内置键盘的公开输入预期

> **读者**：实现与验证 Android 秘密输入边界的人

审批见 `../../docs/reports/审批记录.md` A-022/A-023，来源、固定 commit、文件摘要和二进制格式以 `sources.json` 为准。

- 产品资源 `app-android/src/main/assets/bip39-english.txt` 是规范原始英文词表，随附 MIT 许可。它是全部 2048 个公开词，不是某个测试助记词的词序列。
- `utf8.bin` 由项目外的 CPython 内置 UTF-8 编码器产生，覆盖标量的 1–4 字节边界、NUL、重音的组合/分解原始输入。它只裁定传输字节，不裁定种子派生或 NFKD 规范化。
- 产品输入缓冲只接收整数码点、保留可清零字节，规范化仍由 Rust 负责。

复核二进制预期：

```bash
python3 test-vectors/input/generate.py
```

该脚本先与批准摘要比对，再写回同样的公开字节。修改预期必须先走项目审批，不能从 OMS 输出反推预期。
