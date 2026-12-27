# Changelog

## 未发布 / Unreleased

- 修复 Windows 通过 8.3 短路径打开项目时 `revert_turn` 可能无法恢复文件的问题。指向同一工作区的路径现在共用一把可重入锁。

## v16.2.0-rc.1 (预发布 / Prerelease)

- 会话树支持从历史轮次创建分支、切换对话、可选分支摘要，以及基于 JGit 的工作区联动恢复。
- 恢复前预览文件差异，检查外部修改；失败时保留待恢复记录并支持受控撤销。
- 上下文治理新增动态预算、轮次感知切割、双摘要和最多一次溢出恢复重试。
- 工具执行支持独立文件并行写入、同一文件按序执行，以及结果有序回填。
- 完善后台任务领取失败的退避处理、开源贡献指南和中英文项目首页。

验证范围：74 项定向离线测试全部通过，包括会话树、分支摘要、文件恢复、压缩与工具并行。构建通过。该版本是预发布，完整回归和各平台交互仍需持续验证。

Validation: all 74 focused offline tests passed and the CLI package built successfully. This release is a preview of the current development branch. See [the demo evidence](docs/demo-evidence.md) for reproducible commands and limitations.
