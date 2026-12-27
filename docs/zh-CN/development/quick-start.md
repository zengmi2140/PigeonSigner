# 开发快速开始

> **读者**：首次配置开发环境、从源码构建 Android 应用的协作者与 Agent。

目标是在 macOS 或 Linux 上生成 Debug APK 和未签名 Release APK。Android 构建会从宿主机生成 UniFFI 绑定，桌面读卡依赖 PC/SC 框架。Windows 构建尚未纳入验证范围，其他平台的验证范围见 [验收证据](testing/evidence.md#兼容性与验证范围)。

需要固定工具链时，优先使用[固定环境与可重复构建](reproducible-builds.md)。本文说明直接在 macOS 或 Linux 主机上构建的步骤。

首次构建无需手机、读卡器或真卡。开发电脑可联网准备依赖，产品手机仍须满足[离线部署要求](../02-threat-model.md#3-设备存储与恢复)。

## 1. 获取源码与准备工具

安装 Git、rustup、Python 3 和 ripgrep。macOS 还需要 Xcode Command Line Tools。确认 `clang --version` 和 `python3 --version` 可用，构建脚本和 Gradle 任务会从 `PATH` 查找 Python。构建机也可以用 `OMS_PYTHON` 指定 Python 路径。

```bash
git clone https://github.com/zengmi2140/PigeonSigner.git
cd PigeonSigner
rustup show
cat ci/toolchain.json
```

已有检出时从仓库根目录运行后两条命令。后续命令均在根目录、同一终端执行。按 [Rust 工具链](../../../rust-toolchain.toml) 和[固定版本清单](../../../ci/toolchain.json)准备工具，从官方渠道获取并核对版本与摘要。

| 工具 | 准备方式 |
| --- | --- |
| Rust | rustup 按仓库配置选择工具链。确认已安装 `rustfmt`、`clippy` 及 `aarch64-linux-android`、`x86_64-linux-android` 两个目标 |
| JDK、Gradle | 安装清单中完整版本的 JDK，从 [Gradle 分发目录](https://services.gradle.org/distributions/)取得对应版本并解压。项目当前不提交 Gradle Wrapper，构建脚本支持从 `PATH` 查找 Gradle，也可以用 `OMS_GRADLE` 指定路径 |
| Android SDK、NDK | 用 Android Studio SDK Manager 安装 SDK Platform（`compile_sdk`）、Build Tools（`build_tools`）、Platform Tools 和指定版本的 NDK（`ndk`） |

## 2. 配置路径与安装开发工具

以下示例使用 SDK 默认目录和个人工具目录。按实际安装位置修改路径，只保存在本机。清单更新后同步调整示例中的版本号。

```bash
export OMS_DEV_TOOLS="$HOME/.local/share/oms-dev"
export JAVA_HOME="$(/usr/libexec/java_home -v 17)"  # macOS；Linux 请改为本机 JDK 17 路径
export ANDROID_HOME="$HOME/Library/Android/sdk"  # Linux 常用 "$HOME/Android/Sdk"，以本机为准
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/30.0.16248370"
export OMS_GRADLE="$OMS_DEV_TOOLS/gradle-8.13/bin/gradle"
export OMS_BINDGEN="$OMS_DEV_TOOLS/uniffi-0.31.2/bin/uniffi-bindgen"
export PATH="$JAVA_HOME/bin:$HOME/.cargo/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/build-tools/35.0.0:$PATH"
```

`java_home -v 17` 只按大版本定位。若装有多个 JDK，确认 `java -version` 与清单的 `java` 完全一致，必要时显式指定 `JAVA_HOME` 并更新 `PATH`。

安装缺少的 Cargo 工具，再运行[工具链检查](../../../ci/check-android-toolchain.py)。UniFFI 命令行工具独立安装，产品依赖无需开启 CLI 功能。

```bash
cargo install cargo-ndk --version 4.1.2 --locked
cargo install cargo-deny --version 0.20.2 --locked
cargo install uniffi --version 0.31.2 --features cli --locked \
  --bin uniffi-bindgen --root "$OMS_DEV_TOOLS/uniffi-0.31.2"
python3 ci/check-android-toolchain.py
```

出现 `Pinned Android toolchain passed` 后继续。保留仓库默认的 `target/` 和 `~/.gradle/caches/`，绑定生成和许可资料收集会从这些位置读取文件。

## 3. 首次构建

在 Android Studio 中打开 `app-android`，在 Gradle 设置中选择 Local installation，指向 Gradle 8.13 安装目录，Gradle JDK 选 JDK 17。建议使用带 `src` 的官方完整发行包，避免同步时单独解析 Gradle 源码。若同步报校验错误，先核对工具版本和报告，不要关闭依赖校验。

联网下载锁定依赖并构建。Android Gradle 插件和 Kotlin 版本由[版本目录](../../../app-android/gradle/libs.versions.toml)指定，Gradle 会自动获取。

```bash
cargo fetch --locked
sh scripts/build-android.sh
```

[构建脚本](../../../scripts/build-android.sh)编译宿主 Rust 库，重新生成 Kotlin 绑定，构建 arm64-v8a 和 x86_64 原生库，然后运行 Debug、Release 构建和 lint。成功后在 `app-android/build/outputs/apk/` 下查看产物。

| 相对路径 | 用途 |
| --- | --- |
| `debug/PigeonSigner-debug.apk` | 可安装的调试包 |
| `release/PigeonSigner-release-unsigned.apk` | 未签名候选包，不能直接安装 |

首次运行离线 Gradle 检查前，联网执行一次以下命令。各 JVM 检查共用测试运行时，`sessionChecks` 可拉取这部分依赖，`runtimeInventory` 生成 Release 运行时依赖清单。

```bash
"$OMS_GRADLE" -p app-android --console=plain sessionChecks runtimeInventory
```

## 4. 继续开发

- 定位实现见[代码导航](code-navigation.md)。提交与交付按[贡献指南](../../../CONTRIBUTING.zh-CN.md)和[测试与验收](testing.md)选择检查范围。
- 完整机器检查还需 OpenSSL 和清单 `judges.bitcoin_core` 指定的 Bitcoin Core。将其 `bin` 目录加入 `PATH`，用 `bitcoind -nosettings -version`、`bitcoin-cli -version` 核对版本。regtest 使用隔离的临时节点，无需同步链。
- 运行设备测试前按 [Android 设备验收](testing/android-device-testing.md#1-设备准备与完整回归)准备测试 APK 缓存。重生成向量或运行专项裁判时，再按[向量说明](../../../test-vectors/README.md)准备固定来源和独立工具。

## 5. 常见环境问题

| 现象 | 排查方法 |
| --- | --- |
| 找不到 Gradle 或 bindgen | 用 `ls -l "$OMS_GRADLE" "$OMS_BINDGEN"` 确认变量指向可执行文件。自定义工具根目录时也要设置这两个变量 |
| `Toolchain drift` 或 SDK 文件缺失 | 对照报错中的实际值与清单。检查 `JAVA_HOME` 与 `PATH` 是否一致、`ANDROID_HOME` 下的平台和 Build Tools 是否齐全、`ANDROID_NDK_HOME` 是否指向含 `source.properties` 的版本目录 |
| Gradle 离线找不到依赖 | 回到[首次构建](#3-首次构建)，联网重跑缺失依赖对应的任务。保留锁文件，不用 `--write-locks` 或升级依赖绕过失败 |
| 原生库或 JNA 加载失败 | 检查 Rust 目标和默认输出目录，重跑构建脚本及 JVM 缓存命令。绑定差异先查[生成入口](code-navigation.md#4-桌面工具构建与常规脚本)，再按[定向反馈](testing.md#2-定向反馈)核对 |
| cargo-deny 无法取得缓存锁或更新漏洞库 | 检查并发进程、缓存目录权限和开发机网络。Gradle 离线模式不涵盖 Cargo 或漏洞库更新 |
