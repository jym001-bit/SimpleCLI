<div align="center">

# SimpleCLI

**一个用 Java 实现的终端编程 Agent，在代码库里读源码、改文件、跑测试。**

[![Java 17+](https://img.shields.io/badge/Java-17%2B-97ca00)](pom.xml)
[![Build Maven](https://img.shields.io/badge/build-Maven-d4a10a)](simple-coding-agent/pom.xml)
[![Modes ReAct Plan Team](https://img.shields.io/badge/modes-ReAct%20%C2%B7%20Plan%20%C2%B7%20Team-97ca00)](#常用命令)
[![MCP stdio HTTP](https://img.shields.io/badge/MCP-stdio%20%2B%20HTTP-4c1)](docs/phase-11-mcp-advanced.md)

自研 [ReAct 执行循环](simple-agent-core/src/main/java/com/simplecli/core/AgentExecutionKernel.java) · 多 Agent 协作 · 代码库检索 · 上下文压缩 · JGit 快照

[快速开始](#快速开始) · [常用命令](#常用命令) · [架构](#架构) · [配置](docs/reference-archive.md#快速开始) · [文档](docs/reference-archive.md) · [测试](#开发指南)

</div>

---

![并行执行示意：三个只读工具按 2、3、1 的顺序完成，按 1、2、3 的调用顺序返回结果](img/tool-order.svg)

<sub>并行调用示意 · 线段长度仅供说明，非实测耗时。 <a href="simple-coding-agent/src/main/java/com/simplecli/tool/ToolRegistry.java">查看调度代码</a> · <a href="#开发指南">验证返回顺序</a></sub>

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

想验证页首的例子，可以先读 [ToolRegistryTest](simple-coding-agent/src/test/java/com/simplecli/tool/ToolRegistryTest.java)，再从根目录单独运行并行顺序测试。测试使用模拟工具，无需模型密钥。

```bash
mvn -pl simple-coding-agent -am test "-DskipTests=false" "-Dtest=ToolRegistryTest#shouldExecuteMultipleToolInvocationsInParallelAndKeepResultOrder" "-Dsurefire.failIfNoSpecifiedTests=false"

# 快速回归
mvn test -Pquick
```

构建产物及部分配置沿用 `simplecli` 名称。更多说明见[版本记录与配置参考](docs/reference-archive.md)。

作者 [姜奕名](https://github.com/jym001-bit) · 文档编排参考 [LiziCode](https://github.com/li-kun-star/LiziCode)
