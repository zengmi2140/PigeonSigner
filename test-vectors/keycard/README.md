# Keycard 4.0 协议来源与身份锚

> **读者**：`oms-signer-keycard`、桌面只读探针的实现者与独立复核者

本目录固定 Keycard Applet 4.0 / 4.0.1 的协议来源，以及官方 SDK、CLI 的版本与生产／测试 CA 锚。`sources.json` 是本目录的机器可读来源清单；本项目只记录字段、行为与摘要，不复制、不翻译也不提交上游代码。这里还没有协议向量或实卡结果，Keycard 后端也尚未实现。

## 固定的来源

| id | 项目 | 版本 | 许可证 | 用途 |
| --- | --- | --- | --- | --- |
| `applet-4.0` | keycard-tech/status-keycard | tag `4.0`（commit `c1f85d6`） | Apache-2.0 | SELECT 返回的 98 字节证书与应用版本、Secure Channel v2 握手与信封、CCM 参数 |
| `applet-4.0.1` | keycard-tech/status-keycard | tag `4.0.1`（commit `37393a2`） | Apache-2.0 | 同版本的 SELECT 长度修正；两版都自报 `0x0400` |
| `sdk-keycard-go-v4.0.2` | keycard-tech/keycard-go | tag `v4.0.2`（commit `b08c0f5`） | MPL-2.0 | 官方客户端的证书解析、CA 锚、v2 握手与 CCM 实现 |
| `cli-keycard-cli-v4.0.1` | keycard-tech/keycard-cli | tag `v4.0.1`（commit `7c523fa`） | MPL-2.0 | 官方 CLI；`go.mod` 固定 SDK `v4.0.2`，并提供测试 CA 的选用与签发路径 |

清单逐文件记录 SHA-256。`ci/keycard_fixture_sources.py` 在加载任何夹具前核对 commit、工作区是否干净、每个文件摘要、版本声明与 CA 锚；任何一项不符即拒绝加载，不降级为警告。

## 版本声明

| 声明 | 位置 | 作用 |
| --- | --- | --- |
| `APPLICATION_VERSION = (short) 0x0400` | 两个 Applet 版本的 `KeycardApplet.java` | 4.0 与 4.0.1 同报 `0x0400`，客户端不能靠版本号区分二者 |
| `module github.com/keycard-tech/keycard-go/v4` | SDK `go.mod` | 确认 SDK 的主模块路径与所固定的 tag 一致 |
| `github.com/keycard-tech/keycard-go/v4 v4.0.2` | CLI `go.mod` | 确认 CLI 与固定的 SDK 版本是同一组合，避免 CLI 与 SDK 版本错配 |

## CA 锚与生产锚冲突

证书是 98 字节：33 字节压缩公钥 + CA 签名 `r`(32) + `s`(32) + 恢复号 `v`(1)。客户端用 `v` 从证书自身恢复 CA 公钥，再与可信锚比较，因此锚必须精确固定。

- **测试锚**：状态为 `confirmed`。文档、CLI 与 SDK 公钥一致。加载时使用已批准的 Rust `secp256k1` 库，从固定 CLI 源码内的公开测试标量推导公钥并复核。
- **生产锚**：文档值与 SDK 默认值的冲突仍标记为 `conflicting`。SDK 默认值与 Status 的 Keycard v2 发布公告一致，是唯一候选。两份官方网页公布的公钥字节、URL 与摘录摘要随清单固定；它们证明各来源公布了什么。生产候选和冲突值见[来源清单](sources.json)；启用条件与只读取证见[测试与验收](../../docs/development/测试与验收.md#10-keycard-固定来源入口)。

## 取源与核对

```bash
sh ci/fetch-keycard-upstream.sh
```

脚本把四个固定 commit 取到 `build/upstream-src/keycard/`（`OMS_UPSTREAM_SRC_DIR` 可改），然后调用同一套核对；缓存可重建、被忽略、不提交，也不进入 `check-all`。只跑离线正反例（不需要网络或缓存）用：

```bash
python3 ci/test-keycard-fixture-sources.py
```

## 边界

- 本目录只提供协议来源与身份锚，不构成协议实现、真卡、光学或安全结论；`oms-signer-keycard` 目前只有依赖基线、唯一随机源与会话密钥类型。
- 来源变更、新增协议事实或调整锚必须按 [05 第 2.1 节](../../docs/05-开发方法与验收原则.md#21-ai-审批与-ai-操作裁判)审批，并同步 `sources.json`、`docs/03-架构设计.md` 第 6.1 节与锁文件。
- 上游许可证为 Apache-2.0 / MPL-2.0：只阅读或作为工具运行，不搬运、不逐行翻译代码。
