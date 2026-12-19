# oms-cli account 与 Ian Coleman 离线比对

> 读者：验收 `oms-cli account` 的人

由 AI（Droid）操作，复核要求见 [05 第 2.2 节](../../docs/05-开发方法与验收原则.md#22-复核外部工具的结果)。

- 工具：固定历史来源为 [Ian Coleman 来源清单](sources.json) 中的 Ian Coleman BIP39 `0.5.6` 离线 bundle；脚本运行前按清单核对路径和摘要。该清单记录的是历史来源身份，不替代当前工具政策。
- 运行方式：`compare.py` 用 Playwright 驱动系统 Chrome 无头运行，浏览器上下文离线，拦截所有非 `file://` 请求并记录；当前比较还显式核对 `ci/toolchain.json` 的 Ian Coleman 政策值；本次外部请求为 0。
- 输入：公开 BIP84 测试助记词（取自 `../bip/bip84.json`），无 passphrase，网络选 "BTC - Bitcoin Testnet"，BIP84 页 coin 1、account 0。signet 与 testnet 的扩展公钥版本与 bech32 前缀 `tb` 相同，工具没有单独的 signet 选项。
- 被比对的命令：`cargo run -p oms-cli -- account --network signet --path m/84h/1h/0h --test-seed`。

| 文件 | 内容 |
| --- | --- |
| `ian-coleman-signet-84h-1h-0h.json` | 已固定的工具原始输出：账户 vpub、前 3 个收款与第 1 个找零的路径 / 地址 / 公钥、BIP32 页路径 `m` 的 tpub |
| `compare.py` | 采集与比对脚本 |

比对项（全部通过）：无外部请求；主密钥指纹；描述符中的来源与 tpub；4 个地址各自的路径、地址、公钥。其中 vpub 换成 tpub 前缀、由路径 `m` 的公钥算 hash160 得指纹两步由脚本用 Python 标准库完成，输入全部来自工具输出，属于辅助核对。

## 重新运行

M7 的 `m7-account.json` 使用 A-014 已公开词序号；`generate-m7.py` 在无网络 API 的 Node VM 中运行 [来源清单](sources.json) 指定的固定 Coleman bundle，词表身份引用[既有 input 来源清单](../input/sources.json)，输出 signet 账户与 `/0/0` 公钥。它与既有 Sparrow 观察钱包快照及 Sparrow 导出 PSBT 的公开派生信息核对；这是复用历史证据，不是本次用助记词重新导入 Sparrow，也不把当前 `toolchain.json` 政策值改写成历史来源。复现：`python3 test-vectors/ian-coleman/generate-m7.py [输出文件]`。

`m7-browser-account.json` 是同一输入实际操作 Coleman 0.5.6 浏览器界面的原始公开输出；`generate-m7-browser.py` 使用已安装的 Playwright Chromium，浏览器上下文离线，并拦截所有非 `file://` 请求。脚本按 [来源清单](sources.json) 及[既有 input 来源清单](../input/sources.json) 校验工具与词表，把 vpub 转为 tpub、从根公钥计算指纹，与 `m7-account.json` 和既有 Sparrow 证据比对。两次生成逐字节一致；零外部请求。复现：`python3 test-vectors/ian-coleman/generate-m7-browser.py [输出文件]`。

`card-entropy-oracle.cjs` 供 `../bip/generate-card-entropy-mix.py` 调用：在无网络 API 的 Node VM 中运行来源清单指定的固定 bundle 内的 jsbip39、sjcl、英文词表与 bitcoinjs，把 32 字节熵转为 24 词、种子和 Signet 账户。词表固定身份见[既有 input 来源清单](../input/sources.json)。

词表来源记录中的 python-mnemonic commit 与运行时 Git checkout 核验分别解释。共享 helper 核对词表字节数与 SHA；两个 M7 生成器只读取词表文件，原本不要求 Git checkout，本轮也不新增该要求。原本执行 python-mnemonic Python 模块并核对 Git HEAD 的生成器保留原检查，不能把读取来源字段写成已实测 checkout。

上述脚本各自读取 `OMS_DEV_TOOLS`；未设置时仍使用各脚本原有的 `~/.local/share/oms-dev` fallback。固定来源 helper 不读取环境变量、不创建统一默认目录，也不改变消费者原有的工具根选择。

```bash
python3 test-vectors/ian-coleman/compare.py
```

`compare.py` 每次运行把工具输出和 `oms-cli` 输出写入 `build/ian-coleman/`，不覆盖上表中已提交的文件。
