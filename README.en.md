<h1 align="center">
  <img src="img/simplecli-simi.png" width="72" valign="middle" alt="Simi" /> SimpleCLI
</h1>

<p align="center">
  <strong>A Java coding agent for your terminal.</strong><br/>
  Fix a bug, branch from an earlier conversation and restore the files for the approach you choose.
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-2f855a?style=flat-square" alt="MIT license" /></a>
  <a href="https://github.com/jym001-bit/SimpleCLI/releases"><img src="https://img.shields.io/github/v/release/jym001-bit/SimpleCLI?include_prereleases&amp;style=flat-square" alt="Release" /></a>
  <a href="pom.xml"><img src="https://img.shields.io/badge/Java-17%2B-3572a5?style=flat-square" alt="Java 17+" /></a>
  <a href="simple-coding-agent/pom.xml"><img src="https://img.shields.io/badge/Build-Maven-b34936?style=flat-square" alt="Maven" /></a>
  <a href="https://github.com/jym001-bit/SimpleCLI/actions/workflows/ci.yml"><img src="https://github.com/jym001-bit/SimpleCLI/actions/workflows/ci.yml/badge.svg?branch=master" alt="Java CI (Ubuntu + Windows)" /></a>
</p>

<p align="center">
  <a href="#quick-start"><strong>Quick start</strong></a> · <a href="#session-tree-and-workspace-restore">Watch a branch switch</a> · <a href="#commands">Commands</a> · <a href="#architecture">Architecture</a> · <a href="README.md">简体中文</a>
</p>

<p align="center">
  <img src="img/simplecli-demo.gif" width="860" alt="SimpleCLI repairs a busy loop in a Java Worker. Empty claims drop from 73,812 to 16 in five seconds." /><br/>
  SimpleCLI fixes a busy loop in a Java Worker. Empty claims in five seconds fell from <strong>73,812 to 16</strong>. <a href="docs/demo-evidence.md">Replay the check</a>
</p>

## Quick start

Use JDK 17+ and Maven. Set a provider key in [`.env`](.env.example) at the repository root, for example `DEEPSEEK_API_KEY=your_api_key_here`.

```bash
git clone https://github.com/jym001-bit/SimpleCLI.git
cd SimpleCLI
mvn -pl simple-coding-agent -am package -DskipTests
# Set your key in .env before starting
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
<summary>Prerelease, model selection and semantic search</summary>

[Download v16.2.0-rc.1](https://github.com/jym001-bit/SimpleCLI/releases/tag/v16.2.0-rc.1), extract the archive, configure `.env` and run `java -jar simplecli-16.2.0-rc.1.jar`. For the Simi animation, build the default branch and use a color terminal with the inline renderer at 76 columns by 22 rows or larger.

Switch models with `/model`. File and text search work out of the box. For semantic search, start Ollama and run `ollama pull nomic-embed-text`. [Configuration](docs/reference-archive.md#快速开始)

Try this read-only first task.

```text
Read the root pom.xml, explain each module and locate the CLI entry point. Do not modify files.
```

</details>

## Inside SimpleCLI

### Session tree and workspace restore

Redis and Caffeine share a starting point. Watch the conversation move to Redis while the files still use Caffeine. The workspace follows only after confirmation.

<p align="center">
  <img src="img/simplecli-session-tree.gif" width="860" alt="Switching the conversation to Redis leaves cache=caffeine on disk. After reviewing three changes and confirming, cache.properties reads cache=redis." />
</p>

In a local inline ReAct session, run `/tree` and copy a node ID. Use `/switch <id>` for conversation only. To restore files too, run `/switch <id> --workspace`, review the changes and enter `yes`. Both branches stay available.

[How the demo was recorded](docs/demo-evidence.md#cache-demo) · [Session tree and recovery](docs/phase-24-session-tree-workspace-restore.md)

<details>
<summary>What if a restore fails or the process exits?</summary>

SimpleCLI rechecks the preview before writing. A conflict stops the whole plan. If a write fails midway, SimpleCLI tries to undo its changes without overwriting later edits. After a crash, use `/recovery` to list pending operations and `/recovery inspect <id>` to check one before taking action.

[Restore logic](simple-coding-agent/src/main/java/com/simplecli/snapshot/WorkspaceRestoreService.java) · [Failure tests](simple-coding-agent/src/test/java/com/simplecli/snapshot/WorkspaceRestoreFailureTest.java)

</details>

### Edit independent files in parallel

Up to four independent file writes can run together. Edits to the same file run in order, and the model receives results in the original call order. [Scheduling tests](simple-coding-agent/src/test/java/com/simplecli/tool/ToolParallelCorrectnessTest.java)

**Concurrency check** · [30 local Windows batches per case](docs/demo-evidence.md#tool-scheduling)

| Write workload | Peak writes | Errors |
| --- | ---: | ---: |
| 20 separate files | 4 | 0 |
| 20 edits to one file | 1 | 0 |

**Historical benchmark** · For 20 independent writes, median batch time fell from **179 ms to 62 ms (65.4%)** between the baseline and V2. This [separate local benchmark](docs/architecture/tool-concurrency-report.md) excludes model latency.

<details>
<summary>Watch tool scheduling · 22 seconds</summary>

<p align="center">
  <img src="img/simplecli-tool-scheduling.gif" width="860" alt="Peak concurrent writes reached four for 20 separate files and one for 20 edits to a single file." /><br/>
  <a href="docs/demo-evidence.md#tool-scheduling">Test data and commands</a>
</p>

</details>

### Keep long sessions usable

SimpleCLI offloads large tool outputs, clears older results and summarizes earlier turns. If the model reports a context overflow, it can retry once after compaction. [Context recovery](docs/architecture/context-compaction-recovery.md)

| Five offline fixtures | Result |
| --- | --- |
| Estimated input tokens | 51,620 → 28,007 (**−45.7%**) |
| Key facts retained | 5/5 |
| Tool calls paired with results | 5/5 |
| Duplicate tool executions | 0 |

<details>
<summary>Watch context compaction · 21 seconds</summary>

<p align="center">
  <img src="img/simplecli-context-compaction.gif" width="860" alt="Five offline fixtures used 45.7% fewer estimated tokens after compaction. All retained key facts and valid tool calls." /><br/>
  <a href="docs/demo-evidence.md#context-compaction">Test data and commands</a>
</p>

</details>

### Background tasks and restart recovery

The [task manager](simple-coding-agent/src/main/java/com/simplecli/runtime/task/DurableTaskManager.java) stores tasks in SQLite. Workers renew leases while running. At startup, the manager requeues tasks with expired leases. It checks task state, owner and execution number before accepting results, so a late worker cannot overwrite a newer run. [Reliability tests](.github/workflows/ci.yml)

## Architecture

| Mode | How it runs | Example |
| --- | --- | --- |
| [ReAct](simple-coding-agent/src/main/java/com/simplecli/agent/Agent.java) | Choose the next action from tool results | Debug a failing test |
| [Plan](simple-coding-agent/src/main/java/com/simplecli/agent/PlanExecuteAgent.java) | `/plan` checks dependencies and runs independent steps in parallel | Refactor across modules |
| [Team](simple-coding-agent/src/main/java/com/simplecli/agent/AgentOrchestrator.java) | `/team` coordinates a planner, workers and a reviewer | Implement and review a change |

ReAct, individual Plan tasks and Team workers share an [execution loop](simple-agent-core/src/main/java/com/simplecli/core/AgentExecutionKernel.java) that checks request budgets and cancellation before model calls.

<p align="center">
  <img src="img/simplecli-architecture.svg" width="860" alt="ReAct, plan tasks and team workers share AgentExecutionKernel, which calls the model and dispatches tools. Local ReAct sessions support branching and workspace recovery." />
</p>

<details>
<summary>Explore the five Maven modules</summary>

| Module | Responsibility |
| --- | --- |
| [simple-ai](simple-ai) | Model clients, streaming and tool calls |
| [simple-agent-core](simple-agent-core) | Agent execution loop |
| [simple-coding-agent](simple-coding-agent) | Tools, project memory, permissions and orchestration |
| [simple-tui](simple-tui) | Terminal input and rendering |
| [simple-eval](simple-eval) | Evaluation runs and results |

</details>

[Detailed architecture](docs/architecture/simplecli-architecture.svg) · [Snapshots](docs/phase-18-side-history-snapshot.md) · [Evaluation](benchmarks/simplecli-native-agentbench-v0.1/DEV-PILOT-REPORT-2026-09-04.md)

## Commands

While a task is running, type a message or `/next <question>` and press Enter to queue the next turn. In ReAct, `/steer <instruction>` adds a supplement before the next model request. An already-running tool batch finishes first; a pending batch can be skipped. In Plan / Team, steering is queued for the next turn. Esc cancels the current task. Approval and plan-review prompts own input while active.



| Command | Action |
| --- | --- |
| `/mode ask` · `/cancel` | Request approvals or cancel the current task |
| `/context` · `/compact` · `/resume` | Inspect context settings or resume a project session |
| `/tree` · `/switch <id>` | Navigate, summarize or switch conversation branches |
| `/switch <id> --workspace` | Review and restore files to the target snapshot |
| `/model` | Select a model |
| `/mcp` · `/mcp logs <name>` | Inspect MCP servers and logs |

[Command reference](docs/reference-archive.md) · [MCP](docs/phase-10-mcp-core.md) · [Skills](docs/phase-15-skill-system.md)

## Development

<details>
<summary>Run the tool ordering test and quick regression suite</summary>

Run the [tool ordering test](simple-coding-agent/src/test/java/com/simplecli/tool/ToolRegistryTest.java) from the repository root. It uses simulated tools and needs no API key.

```bash
mvn -pl simple-coding-agent -am test "-DskipTests=false" "-Dtest=ToolRegistryTest#shouldExecuteMultipleToolInvocationsInParallelAndKeepResultOrder" "-Dsurefire.failIfNoSpecifiedTests=false"

# Quick regression suite
mvn test -Pquick
```

</details>

[Contributing](CONTRIBUTING.md) · [Security](SECURITY.md) · [Code of conduct](CODE_OF_CONDUCT.md) · [Changelog](CHANGELOG.md) · [MIT License](LICENSE) · [Third-party notices](THIRD_PARTY.md)

[Default branch merge regression report](docs/architecture/master-merge-regression.md)
