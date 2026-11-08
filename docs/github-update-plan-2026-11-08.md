# GitHub 分批更新清单

日期：2026-11-08。状态：已按功能创建本地提交，尚未推送。下面建议表保留最初规划，实际分组以本节完成记录为准。

## 本次完成记录

- 系统代理实际为 127.0.0.1:7897，已仅在当前仓库配置 http.proxy；fetch 成功。
- 远端 master 为 b65c2f8，本地原起点 d0b7a85。非浅克隆，两者没有共同祖先，不能直接快进推送到 master。
- 在本地分支 `update/2026-11-08-batched` 整理提交：运行时与依赖的 Langfuse 改动合为一批；评测入口一批；Notion 技能一批；历史评测证据一批；项目说明一批。
- JDK 17 下本次 9 个定向测试类共 98 项，0 失败、0 错误；OrderedRecoveryJudgeTest 与 NotionKnowledgeOrganizerIntegrationTest 另行运行成功。首次默认 JDK 下测试依赖不兼容，随后切换 JDK 17；日志保留在 target/github-update-validation*.log。
- 未运行真实模型、Docker 或全量测试；未声称所有中间提交已独立验证。
- 当前文件常见密钥格式扫描只命中已有脱敏测试夹具，未把 .env 加入提交；这不等于完整历史的专业安全审计。
- 推荐推送到同名新分支供审阅，保留远端 master；该新分支包含原本地历史及本次整理提交。由于历史不相连，后续合入 master 需要单独制定整合方案，不强制覆盖远端。
- 推送前仍需用户确认具体分支和提交清单。

## 当前状态

- 本地仓库：`D:\pailcli\simplecli-main`。
- 当前分支：`master`，起点 `d0b7a85`。
- 已按用户提供地址配置 `origin`：`https://github.com/jym001-bit/SimpleCLI.git`。
- 初次连接曾因旧代理失败，现已修复；远端默认分支为 master，历史关系见完成记录。
- 多轮修改尚未提交，相同核心文件包含多阶段修改。以下按功能组织当前结果，不代表恢复了每一轮原始修改。
- 本次已运行定向测试，结果见完成记录；历史实验仍按历史记录展示。

## 建议提交顺序与更新说明

| 批次 | 建议提交标题 | 主要内容和范围 |
| --- | --- | --- |
| 1 | feat(agent): 增加任务理解与执行结果基础类型 | TaskContract、TaskAcceptance、TaskUnderstandingEngine、ExecutionOutcome、FailureRecoveryPolicy 及对应测试；先检查这些类型之间的依赖 |
| 2 | refactor(runtime): 统一执行流程与任务取消状态 | AgentExecutionKernel、RootTaskScope、RootTaskLlmClient，以及 ReAct/Plan/Team、CLI/TUI、后台任务、API、工具与压缩调用点；包含相关测试和现有 benchmark 调用适配 |
| 3 | fix(observability): 完善任务追踪与用量记录 | LangfuseTelemetry 和对应测试；若批次 2 依赖其中的新接口，将所需接口并入批次 2，避免中间提交无法编译 |
| 4 | test(eval): 增加离线与真实模型评测入口 | eval/live 源码与测试、tools 下四个评测脚本、harness-live/harness-offline 的题目定义；不因提交代码启动真实模型 |
| 5 | feat(skill): 增加 Notion 知识整理技能及集成验证 | 项目 .simplecli/skills/notion-knowledge-organizer 中的技能文档及 NotionKnowledgeOrganizerIntegrationTest；确认内容属于可共享项目配置 |
| 6 | docs: 补充架构说明与评测证据 | README、AGENTS、架构与阶段文档、评测指南；历史 results 中的日志、源码副本及 JSON 逐个核对后再决定纳入范围 |

批次 2 范围较大，是因为同一组执行入口已同时引用任务结果、预算和取消机制。不要只按目录机械拆开。正式暂存前还需逐段核对差异；若可以保持每个提交独立编译，再细分。

## 提交与推送前的具体步骤

1. 获取用户指定的 GitHub 仓库地址及目标分支，核对远端历史和本地历史关系；不自动强制推送，也不直接上传全部旧历史。
2. 保存当前基准信息，检查原有暂存内容，按上述依赖顺序审阅并暂存具体路径或差异片段。
3. 检查待提交内容是否包含密钥、个人数据、机器日志、临时产物。尤其检查旧历史是否曾包含敏感文件；新提交不含密钥不代表完整旧历史适合发布。
4. 每一批写明确的提交说明，验证能独立构建；执行与改动相关的确定性测试，记录失败及现有基线。真实模型、Docker 和付费评测另按用户明确授权执行。
5. 在本地建立多次提交，不修改原历史日期。核对提交清单、剩余工作区变化和目标分支。
6. 向用户展示每次提交的哈希、更新说明、验证情况以及将上传的仓库/分支，询问是否推送该清单；确认后执行。

## 后续长期协作

每次在本项目完成实质修改后，主动判断是否形成可以提交的一组更新；整理更新说明后询问用户是否上传。用户确认只覆盖列出的提交和目标，不授权未来自动推送。这个约定已经写入 AGENTS.md，后续进入项目时继续遵循。

用户已提供目标仓库地址，网络与提交整理已经完成，等待确认推送新分支。
