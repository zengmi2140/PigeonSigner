# Pigeon Signer Brand Kit

用于网站、社交媒体、演示和宣传的 Pigeon Signer 品牌素材。所有素材采用纯黑背景、白色主体与橙色点缀。

![素材预览](preview.jpg)

## 文件夹内容

- [svg/](svg/)：19 款矢量素材，适合网站及设计软件，可无损缩放，文字已转为路径，无须安装字体。
- [png/](png/)：28 张 PNG，适合直接插入文档、演示或上传到社交平台。
- [preview.jpg](preview.jpg)：全套素材总览，用于选图。

## 如何选用

- **网站 Logo**：使用 `svg/lockup-horizontal.svg`；仅需图形时使用 `svg/logo-square.svg`。
- **头像与图标**：使用 `png/logo-square-compact.png` 或对应尺寸的 `icon-*.png`。
- **网站首屏**：使用 `website-hero`；需要自行添加标题和按钮时，使用左侧留白的 `website-hero-blank`。
- **链接分享卡片**：使用 `png/social-og.png`，尺寸为 1200 × 630。
- **社交媒体与演示**：按下表选择相应比例的素材。

网站引用示例（将路径替换为网站实际部署路径）：

```html
<img src="/brandkit/svg/lockup-horizontal.svg"
     alt="Pigeon Signer" width="300" height="80">
```

GitHub 中下载单个文件时，打开该文件并选择 **Download raw file**。在网站项目中使用时，将所需文件复制到静态资源目录。

## 素材尺寸与用途

SVG 与对应 PNG 同名；下表尺寸为 PNG 导出尺寸。

| 文件名（不含扩展名） | 尺寸（像素） | 用途 |
| --- | --- | --- |
| `logo-square` | 1024 × 1024 | 主 Logo / 头像，保留安全边距 |
| `logo-square-compact` | 1024 × 1024 | 紧凑方形 Logo |
| `logo-square-airy` | 1024 × 1024 | 留白方形 Logo / 封面 |
| `lockup-horizontal` | 1800 × 480 | 横版品牌标识 |
| `lockup-stacked` | 1080 × 1080 | 竖版品牌标识 |
| `wordmark` | 1800 × 360 | 纯字标，橙色像素点 |
| `website-header` | 1600 × 400 | 网站页头 |
| `website-hero` | 2400 × 1350 | 网站首屏，双行品牌名 |
| `website-hero-blank` | 2400 × 1350 | 网站首屏背景，左侧留空叠加文案 |
| `social-og` | 1200 × 630 | 链接分享卡 / Open Graph |
| `social-square` | 1080 × 1080 | 社交方形封面 |
| `social-portrait` | 1080 × 1350 | 社交竖图 4:5 |
| `story` | 1080 × 1920 | 故事封面 9:16，主体避开上下边缘 |
| `banner-wide` | 1500 × 500 | 横幅 3:1 |
| `video-cover` | 1920 × 1080 | 视频 / 演示封面 16:9 |
| `presentation-cover` | 1920 × 1080 | 演示封面，顶部预留区域 |
| `wallpaper-4k` | 3840 × 2160 | 4K 桌面 / 大屏背景 |
| `pattern` | 1600 × 1200 | 重复品牌纹样 |
| `footer-strip` | 2400 × 320 | 网站页脚 / 宣发落款 |

另有 `icon-32.png`、`icon-48.png`、`icon-64.png`、`icon-128.png`、`icon-180.png`、`icon-192.png`、`icon-256.png`、`icon-512.png`、`icon-2048.png`，均为对应边长的正方形 PNG。图案细节较多，展示尺寸建议至少 64 × 64。

## 使用约定

- 保持原始宽高比例，不拉伸图案；保留适当留白，避免裁切鸽子轮廓。
- 配色：黑色 `#000000`、白色 `#FFFFFF`、橙色 `#F7931A`。
- 所有 SVG 和 PNG 均带黑色背景，不是透明素材。
- SVG 中的品牌文字已转为路径；需要其他文字时，请在设计软件或网页中另行添加。
- 二维码外观是品牌图案，不作为可扫描二维码使用。
