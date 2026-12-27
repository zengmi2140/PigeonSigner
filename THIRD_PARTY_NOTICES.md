# Third-Party Notices

> **Audience**: People using, reviewing, or distributing the project source, test data, and Android packages.

## 1. Scope

Project code is licensed under [MIT](LICENSE-MIT) or [Apache-2.0](LICENSE-APACHE). Third-party code, data, graphics, and trademarks retain their respective ownership and applicable terms. The sections below list bundled runtime resources, development and test data, and brand marks.

## 2. Product runtime dependencies and resources

### Rust and Android dependencies

Third-party notices are available in the Android app under Settings → About Pigeon Signer → Open-source licenses. The components, licenses, and additional notices for each APK are listed in its `assets/licenses/index.json` and the files it references.

The [build script](ci/prepare-licenses.py) collects licenses and notices from the Rust dependency graph, the [Android runtime manifest](ci/data/licenses/runtime-licenses.json), and the local dependency cache. The [upstream license source manifest](ci/data/licenses/license-sources.json) records file sources and SHA-256 hashes, and the [package check](ci/check-package.py) verifies bundled contents. See the [license build data](ci/data/licenses/README.md) for maintenance instructions.

### BIP39 English word list

The app bundles the [BIP39 English word list](app-android/src/main/assets/bip39-english.txt) for mnemonic entry and verification. Copyright (c) 2013-2016 Pavol Rusnak. See the [full MIT license](app-android/src/main/assets/licenses/bip39-wordlist.txt) and the [word list source and hash](test-vectors/input/sources.json).

### Additional notices

The package retains [JNA](app-android/src/main/assets/licenses/upstream/JNA.txt), [libffi](app-android/src/main/assets/licenses/upstream/libffi.txt), and [other original upstream license texts](app-android/src/main/assets/licenses/upstream/). UniFFI's MPL 2.0 license and corresponding upstream source location are listed in the [full MPL 2.0 text](app-android/src/main/assets/licenses/upstream/MPL-2.0.txt) and `mpl_source` in the bundled index.

## 3. Third-party test data

The following data is for development and testing. Some fixtures are bundled in a separate Android test APK and are not included in the product APK. See the [Android build configuration](app-android/build.gradle.kts) for resource groups.

### SeedSigner

The source is [SeedSigner at pinned commit](https://github.com/SeedSigner/seedsigner/tree/e92c4ea60d36dec8a2dec978bac1100e3dbe5892) `e92c4ea60d36dec8a2dec978bac1100e3dbe5892`, licensed under MIT.

- The [PSBT test vectors](test-vectors/psbt/seedsigner.json) use fixtures from `tests/psbt_testing_util.py` and expected results from `tests/test_psbt_parser.py`.
- QR tests use [PSBT examples](test-vectors/qr/psbt-cases.json), [additional examples](test-vectors/qr/psbt-additional-cases.json), and an [account example](test-vectors/qr/account-case.json). Sources and hashes are in the [QR source manifest](test-vectors/qr/sources.json); the directory also includes the [original SeedSigner license](test-vectors/qr/SeedSigner-LICENSE.txt).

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

### ShieldSigner and psbt_faker

The source is [ShieldSigner at pinned commit](https://github.com/3rdIteration/seedsigner/tree/9cd8d6f02188dfd3e91224b6f0971c488b84a733) `9cd8d6f02188dfd3e91224b6f0971c488b84a733`. The [PSBT test vectors](test-vectors/psbt/shieldsigner.json) use files from `tests/data/psbt_test_suite/` and expected results from `tests/psbt_suite_util.py`.

ShieldSigner is a fork of SeedSigner and retains the SeedSigner MIT license above. Its PSBT dataset comes from [psbt_faker](https://github.com/Coldcard/psbt_faker); Coinkite's copyright notice and full MIT license are reproduced below.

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

## 4. Brand marks and trademarks

The Android card selection screen uses the following official graphics solely to identify the respective products; their use does not imply partnership, authorized certification, or endorsement. The logos and trademarks belong to their respective owners and are not relicensed under this project's MIT or Apache-2.0 license.

- The [official Satochip media kit](https://satochip.io/media-kit/) provides the [black transparent logo](app-android/src/main/res/drawable-nodpi/brand_satochip.png), which must be used in accordance with its brand rules.
- The [official Keycard brand assets](https://keycard.tech/en/developers/brand-assets) provide the [orange logo](app-android/src/main/res/drawable-nodpi/brand_keycard.png).

Both graphics were losslessly re-encoded as PNG, retaining their original colors and shapes, and are displayed with their aspect ratios preserved. Sources, download URLs, and file hashes are listed in the [card brand asset manifest](ci/data/card-wallet-logos.json). Public distribution remains subject to each rights holder's brand usage terms.
