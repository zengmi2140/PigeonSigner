# 固定环境与可重复构建

> **读者**：需要在固定工具链中构建、签名或复核 Android APK 的开发者与审查者。

本项目提供 macOS、Linux 和 Docker 三种构建入口。构建只生成 Android APK，不需要手机、读卡器或真卡。产品手机仍须满足[离线部署要求](../02-threat-model.md#3-设备存储与恢复)。

工具版本以 [ci/toolchain.json](../../../ci/toolchain.json) 和 [rust-toolchain.toml](../../../rust-toolchain.toml) 为准。容器还固定 Ubuntu 基础镜像、Temurin JDK、Gradle 分发包、Android command-line tools 和 Linux x86_64 rustup-init 安装器的摘要。安装器版本与摘要取自 [Rust 官方归档](https://static.rust-lang.org/rustup/archive/1.29.4/x86_64-unknown-linux-gnu/rustup-init.sha256)，执行前验证 SHA-256。SDK 管理器安装的 NDK、Build Tools 以及 apt 包未在仓库中逐包固定摘要。构建前检查容器声明与清单，容器内再检查实际工具版本。更新工具版本时，必须同步更新清单、容器参数和构建检查。

Gradle 版本锁约束依赖版本，[校验清单](../../../app-android/gradle/verification-metadata.xml) 同时限定构建插件、依赖文件与元数据的 SHA-256。日常构建使用默认严格校验。升级时在 macOS 和 Linux 容器的独立副本中用 `--write-verification-metadata sha256` 收集构建、测试与 lint 实际需要的文件。核对上游来源和独立下载的摘要后才合并平台差异，同一文件摘要冲突须先调查。不得在 CI 自动改写清单或为通过检查关闭验证。

## 1. Docker 固定环境

需要 Docker Engine 或 Docker Desktop。容器固定使用 `linux/amd64`，Apple Silicon 上由 Docker Desktop 提供兼容运行。源码目录会以可写方式挂载到容器，APK 和构建报告会留在本机。Gradle、Cargo 和 Android 用户缓存使用 Docker volume 保存，不会写入源码目录。

在仓库根目录执行：

```bash
scripts/build-android-container.sh build
scripts/build-android-container.sh release
```

Release 构建完成后，查看：

```text
app-android/build/outputs/apk/release/PigeonSigner-release-unsigned.apk
app-android/build/reports/package.json
app-android/build/reports/runtime-coordinates.json
```

Debug 构建：

```bash
scripts/build-android-container.sh debug
```

在同一固定环境中执行可重复构建校验（默认输出到 `build/reports/reproducible`，也可传入自定义输出目录）：

```bash
scripts/build-android-container.sh reproducible [输出目录]
```

进入容器排查环境：

```bash
scripts/build-android-container.sh shell
```

默认镜像名为 `pigeon-signer-android-build:local`。可以通过 `OMS_ANDROID_IMAGE` 指定其他镜像名，通过 `OMS_ANDROID_CACHE_PREFIX` 隔离缓存组。

容器构建脚本会运行 `cargo fetch --locked`、UniFFI 绑定检查、Gradle Release 构建、lint、运行时依赖清单和 `ci/check-package.py`。它不会生成正式证书签名包。

## 2. macOS 构建

宿主机准备和首次构建见[快速开始](quick-start.md)。复核前执行 `python3 ci/check-android-toolchain.py` 核对实际工具版本，使用 `sh ci/check-android.sh` 检查 Android 构建。

## 3. Linux 构建

在 Linux 宿主机上按[快速开始](quick-start.md)配置 SDK、NDK 与工具路径。需要与 CI 相同的隔离环境时使用[第 1 节](#1-docker-固定环境)。

构建脚本会自动选择 Linux 生成的 `target/debug/liboms_ffi.so`。Gradle、Python 和 UniFFI bindgen 可以从 `PATH` 查找，也可以分别用 `OMS_GRADLE`、`OMS_PYTHON` 和 `OMS_BINDGEN` 指定路径。

## 4. 个人构建与签名

独立复核先保留未签名 Release 原件。以下示例仅生成个人安装包。项目的[产物分类与正式签名流程](testing/release-testing.md)由发布验收文档维护。

自行签名未签名 Release 包时，使用个人保管的 keystore。不要把 keystore、密码或签名参数写入仓库、日志、备份或聊天记录。

```bash
APK=app-android/build/outputs/apk/release/PigeonSigner-release-unsigned.apk
SIGNED=build/PigeonSigner-release-signed.apk
mkdir -p build

"$ANDROID_HOME/build-tools/35.0.0/apksigner" sign \
  --ks "$HOME/.android/pigeon-signer-release.jks" \
  --ks-key-alias pigeon-signer \
  --out "$SIGNED" "$APK"

"$ANDROID_HOME/build-tools/35.0.0/apksigner" verify --verbose --print-certs "$SIGNED"
```

## 5. SHA-256 校验

macOS 使用：

```bash
shasum -a 256 app-android/build/outputs/apk/release/PigeonSigner-release-unsigned.apk
```

Linux 使用：

```bash
sha256sum app-android/build/outputs/apk/release/PigeonSigner-release-unsigned.apk
```

也可以使用 Python 得到跨平台结果：

```bash
python3 - "app-android/build/outputs/apk/release/PigeonSigner-release-unsigned.apk" <<'PY'
import hashlib
import sys
from pathlib import Path

path = Path(sys.argv[1])
print(hashlib.sha256(path.read_bytes()).hexdigest(), path)
PY
```

记录 SHA-256 时同时记录源码 commit、构建入口、工具链清单版本和签名证书指纹。未签名包没有证书指纹。

## 6. 可重复构建和官方 APK 复核

项目的可重复构建脚本会在两个干净源码目录中重建未签名 APK，并比较 APK 字节、ZIP 条目、native 库和绑定。

在 Docker 固定环境中，先完成 `release` 构建，再直接运行：

```bash
scripts/build-android-container.sh release
scripts/build-android-container.sh reproducible build/reports/reproducible
cat build/reports/reproducible/comparison.json
```

在宿主机直接构建时，先生成普通未签名候选包，再执行：

```bash
mkdir -p build/reports
gradle -p app-android --console=plain clean assembleRelease lint runtimeInventory
python3 ci/check-package.py \
  app-android/build/outputs/apk/release/PigeonSigner-release-unsigned.apk
python3 ci/check-reproducible.py --out build/reports/reproducible
cat build/reports/reproducible/comparison.json
```

结果中的 `equal` 必须为 `true`。容器构建是推荐的固定环境入口，适合生成未签名候选包和独立复核构建结果。

比较官方 APK 时，必须使用相同源码 commit、相同构建变体和相同 ABI 范围。签名后的 APK 包含证书和签名块，项目脚本默认比较未签名 Release APK。分发渠道重新签名会改变文件摘要，须分开核对未签名产物与分发证书。

构建检查通过只证明产物与源码和工具链一致。它不替代实体卡、相机和二维码互通验收，也不代表项目经过独立安全审计或满足[真实资产使用前置条件](../02-threat-model.md#使用真实资产前)。
