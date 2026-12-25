<h1 align="center">
  <img src="img/simplecli-mark.svg" width="54" valign="middle" alt="" /> SimpleCLI
</h1>

<p align="center">
  <a href="pom.xml"><img src="https://img.shields.io/badge/Java-17%2B-3572a5?style=for-the-badge" alt="Java 17+" /></a>
  <a href="simple-coding-agent/pom.xml"><img src="https://img.shields.io/badge/Build-Maven-b34936?style=for-the-badge" alt="Maven" /></a>
  <a href="docs/phase-11-mcp-advanced.md"><img src="https://img.shields.io/badge/MCP-stdio%20%7C%20HTTP-257653?style=for-the-badge" alt="MCP stdio and HTTP" /></a>
</p>

<p align="center">
  <strong>简体中文</strong> · <a href="README.en.md">English</a>
</p>

<p align="center">
  <strong>用 Java 构建的终端编程助手。</strong><br/>
  在项目目录里读代码、改文件、跑测试。复杂任务可以先审阅计划，再让多个 Agent 分工执行。
</p>

<p align="center"><a href="#快速开始"><strong>编译运行 →</strong></a></p>

<p align="center">
  <img src="img/simplecli-demo.gif" width="860" alt="SimpleCLI 接入 GLM-5.1 修复满 99 元免运费的边界错误，测试从 2/3 到 3/3 通过" /><br/>
  <sub>SimpleCLI 接入 GLM-5.1 修复满 99 元免运费的边界错误，测试从 2/3 到 3/3 通过<br/>开发版终端记录剪辑 · 读取 Java 源码 → 复现失败 → 审批修改 → 复测通过。已缩短等待时间，按步骤整理输出。</sub>
</p>

## 模型支持

<p>
  <a href="https://www.deepseek.com/"><kbd><img src="img/providers/deepseek.png" width="19" height="19" valign="middle" alt="" /> DeepSeek</kbd></a> &nbsp;
  <a href="https://open.bigmodel.cn/"><kbd><img src="img/providers/glm.png" width="19" height="19" valign="middle" alt="" /> GLM</kbd></a> &nbsp;
  <a href="https://www.kimi.com/"><kbd><img src="img/providers/kimi.png" width="19" height="19" valign="middle" alt="" /> Kimi</kbd></a> &nbsp;
  <a href="https://hunyuan.tencent.com/"><kbd><img src="img/providers/hunyuan.png" width="19" height="19" valign="middle" alt="" /> Hunyuan</kbd></a> &nbsp;
  <a href="https://www.stepfun.com/"><kbd><img src="img/providers/stepfun.svg" width="19" height="19" valign="middle" alt="" /> StepFun</kbd></a>
</p>

在 [`.env`](.env.example) 中配置任一供应商，运行时用 `/model` 切换模型。

## 功能特性

- **探索代码库**　按文件名、文本或语义查找代码，在终端查看工具执行结果。
- **规划与协作**　用 `/plan` 审阅步骤，或用 `/team` 分配规划、执行和审查工作。
- **控制执行**　用 `/mode ask` 开启逐次审批，运行中可用 `/cancel` 请求取消。
- **继续工作**　用 `/resume` 恢复对话，用 `/snapshot` 查看文件快照。
- **扩展工具**　接入 MCP 服务，按需加载项目 Skills。

## 快速开始

准备 **JDK 17 或更高版本**、**Maven** 和一个模型服务的 API Key。已有源码可跳过克隆。

```bash
git clone https://github.com/jym001-bit/SimpleCLI.git
cd SimpleCLI
mvn -pl simple-coding-agent -am package -DskipTests
```

在项目根目录新建 `.env`。以 DeepSeek 为例，将占位符换成自己的密钥。已有配置时只需补充缺少的字段，其他供应商见 [配置模板](.env.example)。

```dotenv
DEEPSEEK_API_KEY=your_api_key_here
```

```bash
java -jar target/simplecli-1.0-SNAPSHOT.jar
```

首次运行可以从一个只读任务开始。

```text
请阅读根目录的 pom.xml，列出各个模块的职责，找到 CLI 入口。只读文件，不修改代码。
```

> [!TIP]
> 普通文件搜索无需本地向量模型。使用默认的 `search_code` 语义检索时，启动 Ollama 并运行 `ollama pull nomic-embed-text`。模型服务、嵌入模型和日志配置见 [配置参考](docs/reference-archive.md#快速开始)。

## 常用命令

| 场景 | 命令 | 用途 |
| --- | --- | --- |
| 先审阅再执行 | `/plan 为登录接口补充边界测试` | 拆解步骤并检查依赖 |
| 分工协作 | `/team 排查并修复测试失败` | 由规划、执行和审查角色协作 |
| 控制执行 | `/mode ask` · `/cancel` | 切换审批模式或请求取消当前任务 |
| 管理上下文 | `/context` · `/resume` | 查看配置或恢复历史对话 |
| 切换模型 | `/model` | 查看供应商和可用模型 |
| 接入外部工具 | `/mcp` · `/mcp logs <name>` | 查看 MCP 服务状态和日志 |

[完整命令表](docs/reference-archive.md#命令) · [MCP 配置](docs/phase-10-mcp-core.md) · [Skills](docs/phase-15-skill-system.md) · [Langfuse 追踪](docs/reference-archive.md#langfuse-观测可选)

## 架构

直接输入任务时，SimpleCLI 运行 ReAct 循环。模型决定下一步需要哪些信息，Java 执行层负责权限检查、工具调度和结果回填。

| 模块 | 职责 |
| --- | --- |
| [simple-ai](simple-ai) | 对接模型服务，处理流式响应和工具调用 |
| [simple-agent-core](simple-agent-core/src/main/java/com/simplecli/core/AgentExecutionKernel.java) | 驱动模型与工具之间的执行循环 |
| [simple-coding-agent](simple-coding-agent) | 管理工具、项目记忆、权限和任务编排 |
| [simple-tui](simple-tui) | 处理终端输入、状态和流式输出 |
| [simple-eval](simple-eval) | 运行评测并记录任务结果 |

[完整架构图](docs/architecture/simplecli-architecture.svg) · [文件快照与恢复](docs/phase-18-side-history-snapshot.md) · [开发评测报告](benchmarks/simplecli-native-agentbench-v0.1/DEV-PILOT-REPORT-2026-09-04.md)

## 开发指南

想验证并行工具的结果回填顺序，可以先读 [ToolRegistryTest](simple-coding-agent/src/test/java/com/simplecli/tool/ToolRegistryTest.java)，再从根目录单独运行并行顺序测试。测试使用模拟工具，无需模型密钥。

```bash
mvn -pl simple-coding-agent -am test "-DskipTests=false" "-Dtest=ToolRegistryTest#shouldExecuteMultipleToolInvocationsInParallelAndKeepResultOrder" "-Dsurefire.failIfNoSpecifiedTests=false"

# 快速回归
mvn test -Pquick
```

构建产物及部分配置沿用 `simplecli` 名称。更多说明见[版本记录与配置参考](docs/reference-archive.md)。

作者 [姜奕名](https://github.com/jym001-bit)
