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
</p>

<p align="center">
  <a href="#install"><strong>Get started</strong></a> · <a href="#session-tree-and-workspace-restore">Watch a branch switch</a> · <a href="#commands">Commands</a> · <a href="#architecture">Architecture</a> · <a href="README.md">简体中文</a>
</p>

<p align="center">
  <img src="img/simplecli-demo.gif" width="860" alt="SimpleCLI repairs a busy loop in a Java Worker. Empty claims drop from 73,812 to 16 in five seconds." /><br/>
  SimpleCLI fixes a busy loop in a Java Worker. Empty claims in five seconds fell from <strong>73,812 to 16</strong>. <a href="docs/demo-evidence.md">Replay the check</a>
</p>

## Install

### Prerelease

[Download v16.2.0-rc.1](https://github.com/jym001-bit/SimpleCLI/releases/tag/v16.2.0-rc.1), extract the archive, configure `.env` and run `java -jar simplecli-16.2.0-rc.1.jar`. For the Simi animation, build the default branch and use a color terminal with the inline renderer at 76 columns by 22 rows or larger.

### Build from source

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

## Inside SimpleCLI

### Session tree and workspace restore

Redis and Caffeine share a starting point. Watch the conversation move to Redis while the files still use Caffeine. The workspace follows only after confirmation.

<p align="center">
  <img src="img/simplecli-session-tree.gif" width="860" alt="Switching the conversation to Redis leaves cache=caffeine on disk. After reviewing three changes and confirming, cache.properties reads cache=redis." />
</p>

In a local inline ReAct session, run `/tree` and copy a node ID. Use `/switch <id>` for conversation only. To restore files too, run `/switch <id> --workspace`, review the changes and enter `yes`. Both branches stay available.

[How the demo was recorded](docs/demo-evidence.md#cache-demo) · [Session tree and recovery](docs/phase-24-session-tree-workspace-restore.md)

### Edit independent files in parallel

Up to four independent file writes can run together. Edits to the same file run in order, and the model receives results in the original call order. [Scheduling tests](simple-coding-agent/src/test/java/com/simplecli/tool/ToolParallelCorrectnessTest.java)

<p align="center">
  <img src="img/simplecli-tool-scheduling.gif" width="860" alt="Peak concurrent writes reached four for 20 separate files and one for 20 edits to a single file." /><br/>
  <a href="docs/demo-evidence.md#tool-scheduling">Test data and commands</a>
</p>

### Keep long sessions usable

SimpleCLI offloads large tool outputs, clears older results and summarizes earlier turns. If the model reports a context overflow, it can retry once after compaction. [Context recovery](docs/architecture/context-compaction-recovery.md)

<p align="center">
  <img src="img/simplecli-context-compaction.gif" width="860" alt="Five offline fixtures used 45.7% fewer estimated tokens after compaction. All retained key facts and valid tool calls." /><br/>
  <a href="docs/demo-evidence.md#context-compaction">Test data and commands</a>
</p>

| Offline check | Observed result |
| --- | --- |
| [Earlier version comparison, 20 independent writes](docs/architecture/tool-concurrency-report.md) | Median 179 → 62 ms (65.4% lower) |
| [Five context fixtures](docs/demo-evidence.md#context-compaction) | Estimated tokens 51,620 → 28,007 (45.7% lower). All five retained key facts and valid tool calls. |

These measurements cover local file operations and estimated context size. End-to-end latency and API costs depend on the model and task.

## Model providers

<p>
  <a href="https://www.deepseek.com/"><kbd><img src="img/providers/deepseek.png" width="19" height="19" valign="middle" alt="" /> DeepSeek</kbd></a> &nbsp;
  <a href="https://open.bigmodel.cn/"><kbd><img src="img/providers/glm.png" width="19" height="19" valign="middle" alt="" /> GLM</kbd></a> &nbsp;
  <a href="https://www.kimi.com/"><kbd><img src="img/providers/kimi.png" width="19" height="19" valign="middle" alt="" /> Kimi</kbd></a> &nbsp;
  <a href="https://hunyuan.tencent.com/"><kbd><img src="img/providers/hunyuan.png" width="19" height="19" valign="middle" alt="" /> Hunyuan</kbd></a> &nbsp;
  <a href="https://www.stepfun.com/"><kbd><img src="img/providers/stepfun.svg" width="19" height="19" valign="middle" alt="" /> StepFun</kbd></a>
</p>

Configure a provider in [`.env`](.env.example). Use `/model` to switch models during a session.

## Commands

| Command | Action |
| --- | --- |
| `/plan <task>` | Break a task into steps and check dependencies |
| `/team <task>` | Coordinate planning, execution and review |
| `/mode ask` · `/cancel` | Request approvals or cancel the current task |
| `/context` · `/compact` · `/resume` | Inspect context settings or resume a project session |
| `/tree` · `/switch <id>` | Navigate, summarize or switch conversation branches |
| `/switch <id> --workspace` | Review and restore files to the target snapshot |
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

[Contributing](CONTRIBUTING.md) · [Security](SECURITY.md) · [Code of conduct](CODE_OF_CONDUCT.md) · [Changelog](CHANGELOG.md) · [MIT License](LICENSE) · [Third-party notices](THIRD_PARTY.md)

[Default branch merge regression report](docs/architecture/master-merge-regression.md)
