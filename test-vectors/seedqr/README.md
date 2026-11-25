# SeedQR 测试向量

> 读者：实现 `oms-signer-seed` 种子二维码解码的 Agent、确认向量的负责人。

状态：**负责人已确认**，包括下文"与基准的差异"中的几项决定。

## 来源

- 基准：SeedSigner commit `e92c4ea60d36dec8a2dec978bac1100e3dbe5892`（MIT，许可证见 `../qr/SeedSigner-LICENSE.txt`）。
  - `docs/seed_qr/README.md`：Test Vector 1–9 和正文 vacuum 示例。
  - `src/seedsigner/models/decode_qr.py`：`detect_segment_type`、`SeedQrDecoder`。
  - `tests/test_seedqr.py`：issue #656 中恰好是合法 UTF-8 的 compact 字节。
- 词表：BIP39 english.txt，按换行连接后 sha256 为 `2f5eed53…4dbda`；生成时用 bip39 2.2.2 的 `src/language/english.rs` 校验。

使用公开规范向量和专为回归测试生成的公开向量。禁止向这些种子对应的钱包打币。

## 重新生成

```bash
/usr/bin/python3 test-vectors/seedqr/generate.py \
  <seedsigner-checkout> <english.txt 或 english.rs> [输出路径]
```

脚本先核对 SeedSigner commit 和词表哈希，不符即退出。之后逐条交叉检查规范里的数字串、比特流、字节串和 BIP39 校验和，任何一处不一致都会断言失败。输出是确定的，两次运行逐字节相同。

## 内容

`seedqr-cases.json` 包含 33 个正向、27 个反向用例。识别顺序见文件的 `detection_order` 字段。

- 正向覆盖 9 个规范向量的 standard 与 compact 两种形式、vacuum 示例、standard 尾部兼容、完整助记词文本及四字母前缀、结尾换行，以及与数字码长度重叠的 51 和 96 字节助记词文本。短版另有 issue #656 的 16 和 32 字节用例及 16 字节可读文本。
- 反向覆盖错误校验和、越界序号、错误长度、数字码非法字符与前缀、未知词、大写、混用前缀与完整词、双空格、空载荷，以及 16 或 32 字节的可识别网址、比特币地址、付款链接及 UR。

## 与基准的差异

- **standard 末尾多余字节，与基准一致**（负责人决定）：SeedSigner 用"载荷长度除以 4"得到词数，末尾 1–3 个字符从不解析。我们同样接受 48–51 或 96–99 字节的载荷，只读前 48 或 96 个字节，末尾 0–3 个字节不管是什么都忽略。
- **按字节计长度**：SeedSigner 按字符计数。两者只在末尾是非 ASCII 字符时才不同。
- **组内字符比基准严格**：SeedSigner 对每 4 个字符调用 Python `int()`，它接受空格、`+`、`_` 等字符。我们要求前 48 或 96 个字节全部是 ASCII 数字。
- **校验和，未在本地核实**：SeedSigner 的 decoder 对 standard SeedQR 不检查校验和，靠 embit 0.8.0 的 `mnemonic_to_seed` 拒绝。我们在解码时直接检查（`standard-bad-checksum`），结果同为拒绝。
- **兼容可读的 compact 字节**。合法 compact 字节可能恰好是可读文本（issue #656 和 `compact-ascii-text-16`）。应用先识别并拒收已知的非种子格式，其余符合短版长度的字节仍可导入，随后由用户核对钱包指纹。
