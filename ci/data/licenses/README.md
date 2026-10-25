# 许可证构建数据

> **读者**：维护 Android 许可证打包及发布包检查的人。

这里是现役构建与包检查使用的固定输入；历史报告目录中的同名文件保留为当时快照，不再由现役工具读取。

| 输入 | 消费者 | 原始快照 |
| --- | --- | --- |
| [runtime-licenses.json](runtime-licenses.json) | app-android/build.gradle.kts 的 prepareLicenseAssets 输入；ci/prepare-licenses.py | [stage3-dependencies](../../../docs/reports/evidence/stage3-dependencies/runtime-licenses.json) |
| [license-sources.json](license-sources.json) | ci/check-package.py 校验上游许可证原文与包内允许条目 | [stage3-package](../../../docs/reports/evidence/stage3-package/license-sources.json) |

首次分离时两个文件与原快照逐字节一致，来源 URL、许可证文本摘要及依赖坐标均不变。后续依赖变化按[既有审批流程](../../../docs/05-开发方法与验收原则.md#21-ai-审批与-ai-操作裁判)更新现役输入；不得覆盖历史快照。生成结果仍在 app-android/build/generated/license-assets/，不是本目录的输入。
