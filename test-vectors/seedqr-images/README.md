# SeedQR 规范图片的亮度帧

> 读者：实现与审查 `oms-signer-seed` 图像解码的人

载荷与预期词序号以 `../seedqr/seedqr-cases.json` 为准；修改图片或预期前按 [05 第 2.1 节](../../docs/05-开发方法与验收原则.md#21-ai-审批与-ai-操作裁判)审批。

这里的 `.luma` 是 SeedSigner 规范 PNG 转成的 240×240 原始 8 位亮度数据，与 Android 相机交给 Rust 的 Y 平面格式相同。图片属于 SeedSigner（MIT，许可证见 `../qr/SeedSigner-LICENSE.txt`）。只保留四张：12 词与 24 词各一张 standard、一张 compact。

| 文件 | 来源 PNG（SeedSigner commit `e92c4ea6`） | `.luma` sha256 |
| --- | --- | --- |
| `vector4_standard.luma` | `docs/seed_qr/img/vector4_standard_12word.png` | `31349ea8…fdab2` |
| `vector4_compact.luma` | `docs/seed_qr/img/vector4_compact_12word.png` | `647ea627…936f0` |
| `vector1_standard.luma` | `docs/seed_qr/img/vector1_standard_24word.png` | `e05765fd…a309c` |
| `vector1_compact.luma` | `docs/seed_qr/img/vector1_compact_24word.png` | `e51b5d3a…983d6` |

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
