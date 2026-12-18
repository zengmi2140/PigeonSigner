# 第三方声明（Third-party notices）

> **读者**：使用、审查或分发项目源码、测试数据及 Android 安装包的人员。

## 1. 适用范围

项目自有代码采用 [MIT](LICENSE-MIT) 或 [Apache-2.0](LICENSE-APACHE) 许可。第三方代码、数据、图形和商标保留各自的权利归属与适用条款。下文分别列出产品随包资源、开发与测试数据以及品牌标志。

## 2. 产品运行时依赖与资源

### Rust 与 Android 依赖

Android 应用内可通过「设置 → 关于 Pigeon Signer → 开源许可」查看第三方声明。每个 APK 对应的组件、许可和附加声明见包内 `assets/licenses/index.json` 及其引用的文件。

[构建脚本](ci/prepare-licenses.py)根据 Rust 依赖图、[Android 运行时清单](ci/data/licenses/runtime-licenses.json)与本地依赖缓存收集许可和声明。[上游许可来源清单](ci/data/licenses/license-sources.json)记录文件来源及 SHA-256，[包体检查](ci/check-package.py)核对随包内容。维护入口见[许可证构建数据](ci/data/licenses/README.md)。

### BIP39 英文词表

应用随包提供 [BIP39 英文词表](app-android/src/main/assets/bip39-english.txt)，用于助记词输入和核对。Copyright (c) 2013-2016 Pavol Rusnak。见 [MIT 许可全文](app-android/src/main/assets/licenses/bip39-wordlist.txt)及[词表来源与摘要](test-vectors/input/sources.json)。

### 附加声明

随包保留 [JNA](app-android/src/main/assets/licenses/upstream/JNA.txt)、[libffi](app-android/src/main/assets/licenses/upstream/libffi.txt) 及[其他上游许可原文](app-android/src/main/assets/licenses/upstream/)。UniFFI 的 MPL 2.0 许可及对应上游源码位置见 [MPL 2.0 全文](app-android/src/main/assets/licenses/upstream/MPL-2.0.txt)和随包索引中的 `mpl_source`。

## 3. 第三方测试数据

以下数据供开发与测试使用。部分夹具会打入独立的 Android 测试 APK，不进入产品 APK。资源分组见 [Android 构建配置](app-android/build.gradle.kts)。

### SeedSigner

来源为 [SeedSigner 固定提交](https://github.com/SeedSigner/seedsigner/tree/e92c4ea60d36dec8a2dec978bac1100e3dbe5892) `e92c4ea60d36dec8a2dec978bac1100e3dbe5892`，采用 MIT 许可。

- [PSBT 测试向量](test-vectors/psbt/seedsigner.json)使用 `tests/psbt_testing_util.py` 中的夹具及 `tests/test_psbt_parser.py` 中的预期结果。
- 二维码测试使用 [PSBT 样例](test-vectors/qr/psbt-cases.json)、[补充样例](test-vectors/qr/psbt-additional-cases.json)和[账户样例](test-vectors/qr/account-case.json)。来源与摘要见[二维码来源清单](test-vectors/qr/sources.json)，该目录另附 [SeedSigner 许可原文](test-vectors/qr/SeedSigner-LICENSE.txt)。

```
MIT License

Copyright (c) 2021 SeedSigner

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

### ShieldSigner 与 psbt_faker

来源为 [ShieldSigner 固定提交](https://github.com/3rdIteration/seedsigner/tree/9cd8d6f02188dfd3e91224b6f0971c488b84a733) `9cd8d6f02188dfd3e91224b6f0971c488b84a733`。[PSBT 测试向量](test-vectors/psbt/shieldsigner.json)使用 `tests/data/psbt_test_suite/` 中的文件及 `tests/psbt_suite_util.py` 中的预期结果。

ShieldSigner 是 SeedSigner 的分支，沿用上方 SeedSigner MIT 许可。其 PSBT 数据集引自 [psbt_faker](https://github.com/Coldcard/psbt_faker)，以下保留 Coinkite 的版权声明与 MIT 许可全文。

```
MIT License

Copyright (c) 2020 Coinkite

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## 4. 品牌标志与商标

Android 卡片选择页使用以下官方图形，仅用于识别对应产品，不表示合作、授权认证或品牌方背书。标志及商标属于各自权利人，不随本项目的 MIT 或 Apache-2.0 许可重新授权。

- [Satochip 官方媒体包](https://satochip.io/media-kit/)提供[黑色透明标志](app-android/src/main/res/drawable-nodpi/brand_satochip.png)，使用时须遵循其品牌规则。
- [Keycard 官方品牌资源](https://keycard.tech/en/developers/brand-assets)提供[橙色标志](app-android/src/main/res/drawable-nodpi/brand_keycard.png)。

两份图形仅作无损 PNG 重编码，保留原色与形状，显示时等比缩放。来源、下载地址与文件摘要见[卡片品牌资源清单](brandkit/card-wallet-logos.json)。公开分发时仍须遵守各权利人的品牌使用条款。
