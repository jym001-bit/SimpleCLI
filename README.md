<h1 align="center">
  <img src="img/simplecli-simi.png" width="72" valign="middle" alt="Simi" /> SimpleCLI
</h1>

<p align="center">
  <strong>用 Java 编写的开源终端编程助手</strong><br/>
  在终端里修复缺陷，从同一轮对话尝试不同方案，再把文件恢复到选中的版本。
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-2f855a?style=flat-square" alt="MIT license" /></a>
  <a href="https://github.com/jym001-bit/SimpleCLI/releases"><img src="https://img.shields.io/github/v/release/jym001-bit/SimpleCLI?include_prereleases&amp;style=flat-square" alt="Release" /></a>
  <a href="pom.xml"><img src="https://img.shields.io/badge/Java-17%2B-3572a5?style=flat-square" alt="Java 17+" /></a>
  <a href="simple-coding-agent/pom.xml"><img src="https://img.shields.io/badge/Build-Maven-b34936?style=flat-square" alt="Maven" /></a>
  <a href="https://github.com/jym001-bit/SimpleCLI/actions/workflows/ci.yml"><img src="https://github.com/jym001-bit/SimpleCLI/actions/workflows/ci.yml/badge.svg?branch=master" alt="Java CI (Ubuntu + Windows)" /></a>
</p>

<p align="center">
  <a href="#快速开始"><strong>快速开始</strong></a> · <a href="#会话树与工作区恢复">观看分支切换</a> · <a href="#常用命令">常用命令</a> · <a href="#架构">架构</a> · <a href="README.en.md">English</a>
</p>

<p align="center">
  <img src="img/simplecli-demo.gif" width="860" alt="SimpleCLI 修复 Java Worker 忙轮询，5 秒内空领取次数从 73,812 降至 16" /><br/>
  修复 Java Worker 忙轮询后，5 秒内空领取次数从 <strong>73,812 降至 16</strong>。<a href="docs/demo-evidence.md">复现实验</a>
</p>

## 快速开始

准备 JDK 17+ 和 Maven。在项目根目录的 [`.env`](.env.example) 里配置一个模型密钥，例如 `DEEPSEEK_API_KEY=your_api_key_here`。

```bash
git clone https://github.com/jym001-bit/SimpleCLI.git
cd SimpleCLI
mvn -pl simple-coding-agent -am package -DskipTests
# 在 .env 中填好密钥后启动
java -jar target/simplecli-1.0-SNAPSHOT.jar
```

<p>
  <a href="https://www.deepseek.com/"><kbd><img src="img/providers/deepseek.png" width="19" height="19" valign="middle" alt="" /> DeepSeek</kbd></a> &nbsp;
  <a href="https://open.bigmodel.cn/"><kbd><img src="img/providers/glm.png" width="19" height="19" valign="middle" alt="" /> GLM</kbd></a> &nbsp;
  <a href="https://www.kimi.com/"><kbd><img src="img/providers/kimi.png" width="19" height="19" valign="middle" alt="" /> Kimi</kbd></a> &nbsp;
  <a href="https://hunyuan.tencent.com/"><kbd><img src="img/providers/hunyuan.png" width="19" height="19" valign="middle" alt="" /> Hunyuan</kbd></a> &nbsp;
  <a href="https://www.stepfun.com/"><kbd><img src="img/providers/stepfun.svg" width="19" height="19" valign="middle" alt="" /> StepFun</kbd></a>
</p>

<details>
<summary>下载预发布版、切换模型与配置语义搜索</summary>

[下载预发布版 v16.2.0-rc.1](https://github.com/jym001-bit/SimpleCLI/releases/tag/v16.2.0-rc.1)，解压后配置 `.env`，运行 `java -jar simplecli-16.2.0-rc.1.jar`。预发布版包含会话树与动态压缩。要体验动图里的 Simi 动画，请从默认分支构建，在支持彩色显示的行内终端运行，窗口至少 76 列、22 行。

用 `/model` 切换模型。普通文件搜索可直接使用。要启用默认语义搜索，启动 Ollama 并运行 `ollama pull nomic-embed-text`。[配置参考](docs/reference-archive.md#快速开始)

首次运行可以试试这个只读任务。

```text
请阅读根目录的 pom.xml，列出各个模块的职责，找到 CLI 入口。只读文件，不修改代码。
```

</details>

## 核心能力

### 会话树与工作区恢复

Redis 和 Caffeine 两个方案从同一轮对话分叉。先切回 Redis 对话，磁盘上仍是 `cache=caffeine`。核对三项文件变更并确认后，配置才变成 `cache=redis`，两个分支都保留。

<p align="center">
  <img src="img/simplecli-session-tree.gif" width="860" alt="从 Caffeine 切到 Redis 对话，预览新增、修改和删除各一个文件，输入 yes 后恢复 Redis 配置" />
</p>

在本地行内 ReAct 会话中，用 `/tree` 查看节点 ID。只切对话用 `/switch <id>`。要同步文件，再执行 `/switch <id> --workspace`，核对预览后在终端输入 `yes`。

[演示记录](docs/demo-evidence.md#cache-demo) · [会话树与恢复机制](docs/phase-24-session-tree-workspace-restore.md)

<details>
<summary>恢复中途失败或进程退出怎么办？</summary>

写入前重新核对预览，发现冲突就停止整批操作。中途写入失败时，SimpleCLI 会尝试撤销已做的改动，保留用户后续的编辑。进程异常退出后，可用 `/recovery` 列出待处理记录，再用 `/recovery inspect <id>` 查看详情。

[恢复逻辑](simple-coding-agent/src/main/java/com/simplecli/snapshot/WorkspaceRestoreService.java) · [故障注入测试](simple-coding-agent/src/test/java/com/simplecli/snapshot/WorkspaceRestoreFailureTest.java)

</details>

### 独立文件并行写，同一文件按顺序改

同一批工具调用中，最多可以同时写入 4 个独立文件。同一文件的编辑按调用顺序执行，所有结果按原顺序返回给模型。[调度正确性测试](simple-coding-agent/src/test/java/com/simplecli/tool/ToolParallelCorrectnessTest.java)

**并发验证** · [Windows 本机，每组 30 轮](docs/demo-evidence.md#tool-scheduling)

| 写入场景 | 并发峰值 | 写入错误 |
| --- | ---: | ---: |
| 20 个独立文件 | 4 | 0 |
| 同一文件编辑 20 次 | 1 | 0 |

**历史性能对照** · 在[另一组本机基准测试](docs/architecture/tool-concurrency-report.md)中，写入 20 个独立文件的批次中位耗时从基线版的 **179 ms 降至 V2 的 62 ms，降低 65.4%**。该数据不含模型请求耗时。

<details>
<summary>观看工具并发调度演示 · 22 秒</summary>

<p align="center">
  <img src="img/simplecli-tool-scheduling.gif" width="860" alt="20 个独立文件写入峰值为 4 路，同一文件连续编辑 20 次时峰值为 1。" /><br/>
  <a href="docs/demo-evidence.md#tool-scheduling">测试数据与复跑命令</a>
</p>

</details>

### 长任务如何保留进度

SimpleCLI 把大段工具输出存到磁盘，清理旧结果，再按对话轮次为较早的内容生成摘要。遇到上下文溢出时，压缩后可重试一次当前请求。[上下文恢复机制](docs/architecture/context-compaction-recovery.md)

| 5 组离线样例 | 结果 |
| --- | --- |
| 估算输入 Token 总量 | 51,620 → 28,007（**−45.7%**） |
| 关键事实保留 | 5/5 |
| 工具调用与结果配对完整 | 5/5 |
| 重复执行工具 | 0 |

<details>
<summary>观看上下文压缩演示 · 21 秒</summary>

<p align="center">
  <img src="img/simplecli-context-compaction.gif" width="860" alt="5 组离线样例的估算 Token 总量缩减 45.7%，关键事实和工具调用关系均保留。" /><br/>
  <a href="docs/demo-evidence.md#context-compaction">测试数据与复跑命令</a>
</p>

</details>

### 后台任务与重启恢复

[任务管理器](simple-coding-agent/src/main/java/com/simplecli/runtime/task/DurableTaskManager.java)把任务写入 SQLite。Worker 执行任务时定期续租。管理器启动时，只把租约已过期的运行中任务重新入队。提交结果时校验任务状态、持有者和执行代次，防止旧 Worker 覆盖新结果。[可靠性测试](.github/workflows/ci.yml)

## 架构

| 模式 | 执行方式 | 适用场景 |
| --- | --- | --- |
| [ReAct](simple-coding-agent/src/main/java/com/simplecli/agent/Agent.java) | 根据工具结果决定下一步 | 排查失败测试 |
| [Plan](simple-coding-agent/src/main/java/com/simplecli/agent/PlanExecuteAgent.java) | `/plan` 校验依赖，并行调度独立步骤 | 跨模块重构 |
| [Team](simple-coding-agent/src/main/java/com/simplecli/agent/AgentOrchestrator.java) | `/team` 由 Planner 拆解、Worker 执行、Reviewer 审查 | 分工实现并交叉审查 |

ReAct、Plan 的单个任务和 Team 的 Worker 共用[执行循环](simple-agent-core/src/main/java/com/simplecli/core/AgentExecutionKernel.java)，每次请求模型前检查预算和取消信号。

<p align="center">
  <img src="img/simplecli-architecture.svg" width="860" alt="三种执行路径共享 AgentExecutionKernel，连接模型与工具。本地 ReAct 会话支持分支和工作区恢复。" />
</p>

<details>
<summary>查看五个 Maven 模块的职责</summary>

| 模块 | 职责 |
| --- | --- |
| [simple-ai](simple-ai) | 对接模型服务，处理流式响应和工具调用 |
| [simple-agent-core](simple-agent-core/src/main/java/com/simplecli/core/AgentExecutionKernel.java) | 驱动模型与工具之间的执行循环 |
| [simple-coding-agent](simple-coding-agent) | 管理工具、项目记忆、权限和任务编排 |
| [simple-tui](simple-tui) | 处理终端输入、状态和流式输出 |
| [simple-eval](simple-eval) | 运行评测并记录任务结果 |

</details>

[完整架构图](docs/architecture/simplecli-architecture.svg) · [文件快照与恢复](docs/phase-18-side-history-snapshot.md) · [开发评测报告](benchmarks/simplecli-native-agentbench-v0.1/DEV-PILOT-REPORT-2026-09-04.md)

## 常用命令

任务执行时，输入普通文字或 `/next <问题>` 后按 Enter，即可排队下一轮。ReAct 中使用 `/steer <补充要求>`，在下一次模型调用前加入当前对话。已经开始的工具批次会先结束，尚未开始的旧批次可被跳过。Plan / Team 中的 `/steer` 会排队下一轮。Esc 取消当前任务，审批或计划审阅期间的输入由对应提示处理。



| 场景 | 命令 | 用途 |
| --- | --- | --- |
| 控制执行 | `/mode ask` · `/cancel` | 切换审批模式或请求取消当前任务 |
| 管理上下文 | `/context` · `/compact` · `/resume` | 查看预算、压缩历史或恢复历史对话 |
| 会话树 | `/tree` · `/switch <id>` | 查看历史节点、可选摘要并切换对话 |
| 工作区恢复 | `/switch <id> --workspace` | 预览文件变更并确认恢复 |
| 切换模型 | `/model` | 查看供应商和可用模型 |
| 接入外部工具 | `/mcp` · `/mcp logs <name>` | 查看 MCP 服务状态和日志 |

[完整命令表](docs/reference-archive.md#命令) · [MCP 配置](docs/phase-10-mcp-core.md) · [Skills](docs/phase-15-skill-system.md) · [Langfuse 追踪](docs/reference-archive.md#langfuse-观测可选)

## 开发指南

<details>
<summary>运行工具顺序测试与快速回归</summary>

想验证并行工具的结果回填顺序，可以先读 [ToolRegistryTest](simple-coding-agent/src/test/java/com/simplecli/tool/ToolRegistryTest.java)，再从根目录单独运行并行顺序测试。测试使用模拟工具，无需模型密钥。

```bash
mvn -pl simple-coding-agent -am test "-DskipTests=false" "-Dtest=ToolRegistryTest#shouldExecuteMultipleToolInvocationsInParallelAndKeepResultOrder" "-Dsurefire.failIfNoSpecifiedTests=false"

# 快速回归
mvn test -Pquick
```

</details>

[开发指南](CONTRIBUTING.md) · [安全反馈](SECURITY.md) · [社区准则](CODE_OF_CONDUCT.md) · [更新日志](CHANGELOG.md) · [MIT 许可证](LICENSE) · [第三方说明](THIRD_PARTY.md)

作者 [姜奕名](https://github.com/jym001-bit)

[默认分支合并回归报告](docs/architecture/master-merge-regression.md)
