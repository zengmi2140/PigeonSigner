# SeedQR 规范图片的亮度帧

> 读者：实现与审查 `oms-signer-seed` 图像解码的人

载荷与预期词序号以 `../seedqr/seedqr-cases.json` 为准；修改图片或预期前按 [05 第 2.1 节](../../docs/05-开发方法与验收原则.md#21-ai-审批与-ai-操作裁判)审批。

这里的 `.luma` 是原始 8 位亮度数据，与 Android 相机交给 Rust 的 Y 平面格式相同。四张 240×240 规范帧由 SeedSigner PNG 转换（MIT，许可证见 `../qr/SeedSigner-LICENSE.txt`），覆盖 12 词与 24 词的 standard 和 compact。

| 文件 | 来源 PNG（SeedSigner commit `e92c4ea6`） | `.luma` sha256 |
| --- | --- | --- |
| `vector4_standard.luma` | `docs/seed_qr/img/vector4_standard_12word.png` | `31349ea8…fdab2` |
| `vector4_compact.luma` | `docs/seed_qr/img/vector4_compact_12word.png` | `647ea627…936f0` |
| `vector1_standard.luma` | `docs/seed_qr/img/vector1_standard_24word.png` | `e05765fd…a309c` |
| `vector1_compact.luma` | `docs/seed_qr/img/vector1_compact_24word.png` | `e51b5d3a…983d6` |

四张 160×160 回归帧取自 `seedqr-cases.json` 的同名用例。ReportLab 4.4.9 以 byte mode、L 级纠错生成模块矩阵。将每个模块放大为边长 `160 // (矩阵边长 + 8)` 的像素方块后居中置于白底。

| 文件 | `.luma` sha256 |
| --- | --- |
| `mnemonic-text-51-bytes.luma` | `1bc41fdfe663d76bdaf22fde130f620c2ccd46fd233576918a3d0129cddac04b` |
| `compact-ascii-text-16.luma` | `c959d23548d4275e3380ad5e12a9b261abb5ece1d13fa4026600246c6ce0c053` |
| `not-seed-short-https-url.luma` | `2b56d2a60fd01cdc332d431384c5a9867c77a7f795cf7a4a2b88f610b127c4be` |
| `not-seed-short-bitcoin-uri.luma` | `2a3093d39a7d097c2faa9acc3a4dc44743f4143ea8f6a4762cd5e4c88f22852d` |

## 重新生成

```bash
cd test-vectors/seedqr-images
java ToLuma.java <seedsigner-checkout> . \
  docs/seed_qr/img/vector4_standard_12word.png 71d8acb98237b4c758b349b2223c2be08539b91fbeccd030b6f143073a88f2aa vector4_standard \
  docs/seed_qr/img/vector4_compact_12word.png 61b023b0d6eec0b0bbe9efdc94795c3b93100a145ab22bc20d74868cd09abee8 vector4_compact \
  docs/seed_qr/img/vector1_standard_24word.png 6e7e0b79bb3e580b559f9176477a5ffb93ca84fa20913a6f4bf9118e6b8fd867 vector1_standard \
  docs/seed_qr/img/vector1_compact_24word.png ff11adb82fd84a798be337d4c3655c232087a520e19bf364cbad130c1cca2fc2 vector1_compact
```

`ToLuma.java` 只用 JDK 标准库，先核对 PNG sha256。生成结果与早期用 Pillow 转换的 `vector4_standard`、`vector1_compact` 逐字节一致。
