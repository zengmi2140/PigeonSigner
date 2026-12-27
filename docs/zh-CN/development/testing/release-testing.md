# 发布验收

> **读者**：负责构建、核验和分发 Android 安装包的开发者与发布维护者。

每次发布按[第 4 节](#4-公开分发检查清单)执行。机器检查、构建比对和正式包核验随版本重做。功能验收按[第 3 节](#3-按改动回归与复用证据)确定范围，未受影响且已有合格证据的功能直接复用。

## 1. 构建产物与可重复构建

### 构建产物用途总表

包名由 `ci/android-package-id.txt` 固定为 `com.pigeonsigner.app`（测试包 `com.pigeonsigner.app.test`），禁用退役包 `org.oms.signer.redesign`。仓库内共有 5 种 APK 构建产物，严禁混用：

| 产物 / 后缀 | 构建方式 | 签名密钥 | 用途 | 禁止用途 |
| --- | --- | --- | --- | --- |
| `debug/PigeonSigner-debug.apk` | `sh scripts/build-android.sh` 或 `assembleDebug` | 开发机 debug key | 日常开发、模拟器与 Debug 测试套件 | 禁止分发给用户、禁止用于真资产 |
| `0.1.0-keycard-bip86-acceptance`（Debug） | `-Poms.keycardBip86Acceptance=true assembleDebug` | 开发机 debug key | 隔离产物目录的 Keycard BIP86 专项 Debug 验收（Rust 侧为空特性，产品构建已默认启用 `P2TR`） | 禁止当作发布候选；`check-package.py` 拒绝该后缀 |
| `release/PigeonSigner-release-unsigned.apk` | `./ci/check-all.sh` 或普通 `assembleRelease` | **未签名** | 可重复构建基准、包内容护栏检查与正式签名输入 | 无法直接安装；不能直接当作内部可安装包 |
| `0.1.0-release-test`（Release） | `-Poms.releaseTest=true assembleRelease` | 开发机 debug key | 内部设备 Release 回归与负责人点对点内部测试（加载 `proguard-release-test.pro` 测试保留规则） | 禁止公开发布、禁止用于真资产；`check-package.py` 的普通候选包检查和正式签名检查均拒绝该后缀 |
| 正式证书签名发布 APK | 对已检查的普通未签名候选 APK 用正式证书签名 | 正式发布证书（负责人保管） | 通过第 4 节检查后公开分发 | 未经批准不得公开下载 |

### 未签名候选包

在同一干净源码提交上依次执行，任一步失败都停止交付。按[快速开始](../quick-start.md)设置工具路径，后续命令在同一终端执行。

先归档未签名 APK，再比对重建结果。需要内部测试包时另见[内部测试包交付](#内部测试包交付)。

```bash
./ci/check-all.sh &&
mkdir -p build/reports &&
archive=$(mktemp -d build/reports/candidate.XXXXXX) &&
release=app-android/build/outputs/apk/release &&
unsigned="$archive/PigeonSigner-release-unsigned.apk" &&
cp "$release/PigeonSigner-release-unsigned.apk" "$unsigned" &&
git rev-parse HEAD &&
shasum -a 256 "$unsigned" &&
python3 ci/check-reproducible.py --out "$archive/reproducible"
```

脚本在两个临时源码目录分别重建，核对 APK 字节、ZIP 条目、原生库和绑定，并与原构建目录的未签名候选比较。它复用开发机工具及依赖缓存，不能证明全新机器安装成功。未签名包记录源码提交与文件 SHA-256，证书指纹记为“不适用”。

## 2. 正式 APK 签名检查

获得正式签名授权后，用正式密钥签署已检查的普通候选 APK。以负责人预先确认的正式证书 SHA-256 指纹核验最终分发文件。`APK_PATH` 是待分发文件路径，`RELEASE_CERT_SHA256` 是 64 位十六进制指纹，取自可信的正式证书记录。

```bash
python3 ci/check-package.py "$APK_PATH" --release-cert-sha256 "$RELEASE_CERT_SHA256" &&
aapt dump badging "$APK_PATH" &&
shasum -a 256 "$APK_PATH"
```

检查同时核对包内容、Android APK v2/v3 签名及唯一签名证书。未签名、签名损坏、调试证书、指纹不符及带 `-release-test` / `-keycard-bip86-acceptance` 版本后缀的包均被拒绝。记录最终分发 APK 的 SHA-256、实际签名证书 SHA-256 和包体检查结果。日常检查使用普通未签名候选，只执行包内容检查。

## 3. 按改动回归与复用证据

以[验收证据](evidence.md)或可复核的[验证记录](../testing.md#证据与记录)中实际通过的版本为基线，比较到本次最终提交的全部差异，包括依赖、构建配置和共用组件。不同功能可引用不同基线。

- **直接复用**。已有结果覆盖目标场景和运行条件，且差异不影响该结论时，只记录证据出处、覆盖范围与复用理由，不重复跑设备、真卡或光学流程。
- **定向补验**。行为或验证条件变化、证据缺失或不能判断影响时，补验相关路径及相邻流程。影响无法隔离时扩大范围，必要时执行[完整设备回归](android-device-testing.md#完整设备入口)。
- **判断结果**。按[外部裁判要求](../../05-development-principles.md#3-外部裁判每一条安全性结论都由项目外的工具裁定)记录新结果。模拟器与注入帧不能证明真卡或光学通过。缺少必要证据的安全关键改动不得发布，未测组合不得列为已验证。

| 改动涉及 | 选择对应回归 |
| --- | --- |
| 账户、钱包或多签策略 | 用 Sparrow 比对收款地址 0–2 和至少一个找零地址。核对临时钱包退出、保存钱包重锁、多签有限验证警示及未证找零按付款展示 |
| 交易核验、授权或签名 | 对照 BIP 与 SeedSigner 正反向量，核对金额、地址、费用、换卡拒签和中断续签。单输入及多输入签名用 Sparrow 与 Bitcoin Core 核验并最终化 |
| 扫码、编码或卡片协议 | 按[硬件卡验收](hardware-card-testing.md)取得对应授权，实测受影响的卡片和光学往返。按[二维码规范](../../protocols/qr-codes.md)覆盖格式、异常分片、容量边界及单签与多签回传 |
| 设备、秘密或生命周期 | 按[设备验收](android-device-testing.md)和[安全模型](../../02-threat-model.md#4-秘密处理与生命周期)核对输入、擦除、取消、失焦、锁屏、进程终止、截图与悬浮窗保护 |

扩大兼容范围时，按新增卡片、Applet 和设备组合补验签名、语言、布局、窗口保护与软件渲染回退。接入新的观察钱包时，实扫两种账户导出格式、UR `bytes` PSBT、BSMS 1.0 与 UR `crypto-output`，核对严格模式与费用未核验提示。测试网广播须另行授权。

## 4. 公开分发检查清单

公开源码与分发 APK 分别批准。首次公开或相关配置变化时，核实分支保护、远端强制检查与 GitHub 私密漏洞报告，并同步核对 [安全报告指南](../../../../SECURITY.zh-CN.md)。外部审阅不作为发布前置条件。

每个版本在发布记录中逐项确认，保存命令、结果、证据引用、未测范围与批准结论。

1. **锁定版本**。确认仓库已公开、保护规则和报告渠道有效。记录最终提交、应用 ID、版本名与版本号，核对本版变更、依赖许可和第三方声明。
2. **构建并检查**。按[第 1 节](#1-构建产物与可重复构建)执行完整 `./ci/check-all.sh` 和可重复构建比对。确认候选包无联网权限、秘密日志、测试助记词或故障注入代码。
3. **确认回归与审批**。按第 3 节区分复用和本版实测。逐项确认[安全关键改动](../../05-development-principles.md#23-安全关键改动的审查)已获维护者最终批准。提交变更后从第 1 步重新核对。
4. **签名并核验**。取得正式签名授权后，按[第 2 节](#2-正式-apk-签名检查)检查本次最终文件。核对包名、版本和正式证书，归档 APK 与证书 SHA-256。文件变化后重新核验。
5. **批准分发**。核对本次发布说明是否包含英文和简体中文（英文在前），并逐项比对两版的变更、风险提示和已知限制。确认中英文 README 均已披露代码主要由 AI 编写，发布说明无需重复披露。中英文 README 与发布说明均须准确披露审计状态、资金风险、小额使用建议及实测限制。未经独立安全审计时须明确写明。核对[真实资产使用条件](../../02-threat-model.md#使用真实资产前)，取得负责人单独的分发批准后，仅发布与已核验摘要一致的 APK。

## 内部测试包交付

仅在设备回归或内部交付需要 Release Test 包时执行。接续第 1 节，在同一终端构建并核对开发机调试证书 SHA-256。证书变化时先确认原因，不自动卸载现有应用。

```bash
"$OMS_GRADLE" -p app-android --offline --console=plain -Poms.releaseTest=true assembleRelease &&
internal="$archive/PigeonSigner-release.apk" &&
cp "$release/PigeonSigner-release.apk" "$internal" &&
git rev-parse HEAD &&
shasum -a 256 "$unsigned" "$internal" &&
apksigner verify --verbose --print-certs "$internal"
```

**离线比对**。内部包带 `-release-test` 后缀，不能用 `ci/check-package.py` 的候选包入口验收。以下命令只调用[设备检查脚本](../../../../ci/check-android-device.py)的两个比较函数，不连接设备、不安装 APK。

```bash
python3 - "$unsigned" "$internal" <<'PY'
from pathlib import Path
import runpy
import sys

checks = runpy.run_path("ci/check-android-device.py")
candidate, internal = map(Path, sys.argv[1:])
manifest = checks["release_manifest"]
payload = checks["release_payload"]
if manifest(candidate) != manifest(internal, test_build=True):
    sys.exit("Manifest differs beyond the test version suffix")
if payload(candidate) != payload(internal):
    sys.exit("Unexpected APK payload differences")
print("Internal APK comparison passed")
PY
```

Manifest 只允许版本后缀不同。其余 ZIP 条目按内容摘要比对，签名文件、DEX 和 R8 基准配置文件除外。此比对不能证明两包的 DEX 相同或内部包可公开发布。按[证据与记录](../testing.md#证据与记录)记录源码提交、两份文件摘要、内部包证书指纹、比对结果与未测范围，保留本次归档。USB 按[验收范围规则](../testing.md#验收范围规则)选择定点检查，内部交付无需完整设备回归。
