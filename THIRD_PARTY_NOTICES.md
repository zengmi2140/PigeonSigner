# Third-party notices

This repository includes test data copied from the projects below. The data is
used only by tests and is not part of any shipped binary.

## SeedSigner

- Source: https://github.com/SeedSigner/seedsigner, commit `e92c4ea60d36dec8a2dec978bac1100e3dbe5892`
- Used in: `test-vectors/psbt/seedsigner.json` (PSBT fixtures from `tests/psbt_testing_util.py`
  and expectations from `tests/test_psbt_parser.py`)
- License: MIT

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

## ShieldSigner and the psbt_faker corpus

- Source: https://github.com/3rdIteration/seedsigner (ShieldSigner), commit
  `9cd8d6f02188dfd3e91224b6f0971c488b84a733`
- Used in: `test-vectors/psbt/shieldsigner.json` (PSBT files from
  `tests/data/psbt_test_suite/` and expectations from `tests/psbt_suite_util.py`)
- License: MIT. ShieldSigner is a SeedSigner fork under the SeedSigner MIT
  license above. Its PSBT corpus is vendored from psbt_faker
  (https://github.com/Coldcard/psbt_faker, MIT, Copyright (c) 2020 Coinkite),
  whose notice follows.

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

## 卡片品牌标志

Android卡片选择页使用Satochip与Keycard官方公开图形，仅用于识别对应产品，不表示合作、授权认证或品牌方背书。品牌标志及商标属于各自权利人，不随本项目MIT/Apache-2.0许可重新授权。原色与形状不修改，来源、下载地址及文件摘要见`brandkit/card-wallet-logos.json`。

Satochip标志来自 https://satochip.io/media-kit/ ，使用须遵循其品牌规则；采用官方黑色透明图形，不是将彩色图自行转为单色。Keycard标志来自 https://keycard.tech/en/developers/brand-assets ，采用其官方橙色图形。公开分发时仍应遵守权利人的品牌使用条款。
