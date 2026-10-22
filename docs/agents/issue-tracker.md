# 任务管理：GitHub Issues

> **读者**：创建、分诊和执行项目任务的 Agent 与负责人。

任务与需求使用当前仓库的 GitHub Issues，通过 `gh` CLI 操作。
仓库由 Git remote 确定；在不同工作目录操作时显式指定 `--repo`。

## 常用操作

- 创建：`gh issue create --title "标题" --body-file issue.md`
- 读取：`gh issue view <编号> --comments`
- 列表：`gh issue list --state open`
- 修改正文：`gh issue edit <编号> --body-file issue.md`
- 评论：`gh issue comment <编号> --body-file comment.md`
- 添加或移除标签：`gh issue edit <编号> --add-label <标签>` / `--remove-label <标签>`
- 关闭或重开：`gh issue close <编号>` / `gh issue reopen <编号>`

多行正文通过文件传入，保留真实换行。

## 分诊范围

PRs as a request surface: no.

外部 PR 不纳入 triage 的需求队列。

## 技能约定

技能要求“发布到任务管理系统”时，创建 GitHub Issue。
要求“读取相关任务”时，读取对应 Issue 的正文、标签与评论。

wayfinder 使用一个总览 Issue 和若干子任务 Issue；
优先使用 GitHub 子任务及阻塞依赖关系。
功能不可用时，总览正文维护任务列表，子任务正文注明
`Part of #<编号>` 和 `Blocked by: #<编号>`。
领取时分配给执行者，完成后记录结果并关闭，再更新总览。

项目规范、阶段进度与验收报告仍以仓库文档为准；
Issue 引用对应文档，记录具体任务的范围、验收条件和执行状态。
