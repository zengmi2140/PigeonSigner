# 许可证构建数据

> **读者**：维护 Android 许可证打包及发布包检查的人。

本目录保存 Android 构建和包检查使用的固定输入。

| 输入 | 用途 |
| --- | --- |
| [runtime-licenses.json](runtime-licenses.json) | [Gradle 构建配置](../../../app-android/build.gradle.kts)中的 `prepareLicenseAssets` 任务和 [ci/prepare-licenses.py](../../prepare-licenses.py) 用它收集运行时依赖的许可证。 |
| [license-sources.json](license-sources.json) | [ci/check-package.py](../../check-package.py) 用它校验上游许可证原文与包内允许条目。 |

依赖变化时，按[审批流程](../../../docs/05-开发方法与验收原则.md#21-ai-审批与-ai-操作裁判)更新对应清单。构建生成的许可证文件位于 `app-android/build/generated/license-assets/`。
