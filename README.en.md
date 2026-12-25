<h1 align="center">
  <img src="img/simplecli-mark.svg" width="54" valign="middle" alt="" /> SimpleCLI
</h1>

<p align="center">
  <a href="pom.xml"><img src="https://img.shields.io/badge/Java-17%2B-3572a5?style=for-the-badge" alt="Java 17+" /></a>
  <a href="simple-coding-agent/pom.xml"><img src="https://img.shields.io/badge/Build-Maven-b34936?style=for-the-badge" alt="Maven" /></a>
  <a href="docs/phase-11-mcp-advanced.md"><img src="https://img.shields.io/badge/MCP-stdio%20%7C%20HTTP-257653?style=for-the-badge" alt="MCP stdio and HTTP" /></a>
</p>

<p align="center">
  <a href="README.md">简体中文</a> · <strong>English</strong>
</p>

<p align="center">
  <strong>A terminal coding agent built in Java.</strong><br/>
  Explore a codebase, review a plan, and run tests without leaving your terminal.
</p>

<p align="center"><a href="#install"><strong>Build and run →</strong></a></p>

<p align="center">
  <img src="img/simplecli-demo.gif" width="860" alt="SimpleCLI with GLM-5.1 fixes a shipping fee bug at exactly 99 yuan. Tests go from 2/3 to 3/3 passing." /><br/>
  <sub>SimpleCLI with GLM-5.1 fixes a shipping fee bug at exactly 99 yuan. Tests go from 2/3 to 3/3 passing.<br/>Edited terminal replay from the development build (Chinese UI). Reads Java files, reproduces the failure, applies an approved fix and reruns tests. Output grouped by step.</sub>
</p>

## Model providers

<p>
  <a href="https://www.deepseek.com/"><kbd><img src="img/providers/deepseek.png" width="19" height="19" valign="middle" alt="" /> DeepSeek</kbd></a> &nbsp;
  <a href="https://open.bigmodel.cn/"><kbd><img src="img/providers/glm.png" width="19" height="19" valign="middle" alt="" /> GLM</kbd></a> &nbsp;
  <a href="https://www.kimi.com/"><kbd><img src="img/providers/kimi.png" width="19" height="19" valign="middle" alt="" /> Kimi</kbd></a> &nbsp;
  <a href="https://hunyuan.tencent.com/"><kbd><img src="img/providers/hunyuan.png" width="19" height="19" valign="middle" alt="" /> Hunyuan</kbd></a> &nbsp;
  <a href="https://www.stepfun.com/"><kbd><img src="img/providers/stepfun.svg" width="19" height="19" valign="middle" alt="" /> StepFun</kbd></a>
</p>

Configure a provider in [`.env`](.env.example). Use `/model` to switch models during a session.

## Features

- **Explore a repository.** Search files, follow references and read tool results as they arrive.
- **Plan and delegate.** Use `/plan` to review steps or `/team` to split planning, implementation and review across agents.
- **Control execution.** Switch to `/mode ask` for approvals and use `/cancel` to interrupt a task.
- **Resume work.** Reopen a conversation with `/resume` or inspect file snapshots with `/snapshot`.
- **Extend the toolset.** Connect MCP servers and load project skills on demand.

## Install

You need JDK 17 or later, Maven and an API key from a supported provider.

```bash
git clone https://github.com/jym001-bit/SimpleCLI.git
cd SimpleCLI
mvn -pl simple-coding-agent -am package -DskipTests
```

Create `.env` in the repository root. For DeepSeek, replace the placeholder below with your own key. Keep existing settings if the file already exists.

```dotenv
DEEPSEEK_API_KEY=your_api_key_here
```

```bash
java -jar target/simplecli-1.0-SNAPSHOT.jar
```

Try a read-only task first.

```text
Read the root pom.xml, explain each module and locate the CLI entry point. Do not modify files.
```

> [!TIP]
> File and text search work without embeddings. For the default semantic search setup, start Ollama and run `ollama pull nomic-embed-text`.

## Commands

| Command | Action |
| --- | --- |
| `/plan <task>` | Break a task into steps and check dependencies |
| `/team <task>` | Coordinate planning, execution and review |
| `/mode ask` · `/cancel` | Request approvals or cancel the current task |
| `/context` · `/resume` | Inspect context settings or resume a project session |
| `/model` | Select a model |
| `/mcp` · `/mcp logs <name>` | Inspect MCP servers and logs |

## Architecture

The ReAct loop alternates between model requests and tool execution. The Java runtime checks permissions, schedules tools and returns results in call order.

| Module | Responsibility |
| --- | --- |
| [simple-ai](simple-ai) | Model clients, streaming and tool calls |
| [simple-agent-core](simple-agent-core) | Agent execution loop |
| [simple-coding-agent](simple-coding-agent) | Tools, project memory, permissions and orchestration |
| [simple-tui](simple-tui) | Terminal input and rendering |
| [simple-eval](simple-eval) | Evaluation runs and results |

## Development

Run the [tool ordering test](simple-coding-agent/src/test/java/com/simplecli/tool/ToolRegistryTest.java) from the repository root. It uses simulated tools and needs no API key.

```bash
mvn -pl simple-coding-agent -am test "-DskipTests=false" "-Dtest=ToolRegistryTest#shouldExecuteMultipleToolInvocationsInParallelAndKeepResultOrder" "-Dsurefire.failIfNoSpecifiedTests=false"

# Quick regression suite
mvn test -Pquick
```

Further reading (Chinese) · [Command reference](docs/reference-archive.md) · [Snapshots](docs/phase-18-side-history-snapshot.md) · [Evaluation](benchmarks/simplecli-native-agentbench-v0.1/DEV-PILOT-REPORT-2026-09-04.md)
