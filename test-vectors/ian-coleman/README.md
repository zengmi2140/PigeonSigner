# oms-cli account 与 Ian Coleman 离线比对

> 读者：验收阶段 1 `oms-cli account` 的人

由 AI（Droid）操作，按 `../../docs/05-开发方法与验收原则.md` 第 2.1 节的裁判规则执行。

- 工具：Ian Coleman BIP39 0.5.6 离线版 `~/.local/share/oms-dev/bip39-0.5.6/bip39-standalone.html`，SHA256 `129b0350…695a`，脚本运行前核对。
- 运行方式：`compare.py` 用 Playwright 驱动系统 Chrome 无头运行，浏览器上下文离线，拦截所有非 `file://` 请求并记录；本次外部请求为 0。
- 输入：公开 BIP84 测试助记词（取自 `../bip/bip84.json`），无 passphrase，网络选 "BTC - Bitcoin Testnet"，BIP84 页 coin 1、account 0。signet 与 testnet 的扩展公钥版本与 bech32 前缀 `tb` 相同，工具没有单独的 signet 选项。
- 被比对的命令：`cargo run -p oms-cli -- account --network signet --path m/84h/1h/0h --test-seed`。

| 文件 | 内容 |
| --- | --- |
| `ian-coleman-signet-84h-1h-0h.json` | 工具原始输出：账户 vpub、前 3 个收款与第 1 个找零的路径 / 地址 / 公钥、BIP32 页路径 `m` 的 tpub |
| `oms-cli-signet-84h-1h-0h.txt` | `oms-cli` 原始输出 |
| `compare.py` | 采集与比对脚本 |

比对项（全部通过）：无外部请求；主密钥指纹；描述符中的来源与 tpub；4 个地址各自的路径、地址、公钥。其中 vpub 换成 tpub 前缀、由路径 `m` 的公钥算 hash160 得指纹两步由脚本用 Python 标准库完成，输入全部来自工具输出，属于辅助核对。

## 重新运行

```bash
python3 test-vectors/ian-coleman/compare.py
```
