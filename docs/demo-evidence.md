# SimpleCLI 演示说明 / Demo evidence

<p align="center"><img src="../img/simplecli-simi.png" width="80" alt="Simi, SimpleCLI mascot" /></p>

## Worker 空队列忙轮询修复 / Idle Worker busy-polling fix

2026-12-27，在 Linux 服务器的隔离 Docker 容器中运行 SimpleCLI，使用 Magpie 的 `auto/gpt-6.2-sol` 路由进行真实模型调用。实验从当前 Worker 源码重现之前的缺陷，将空领取分支恢复为提前 `continue` 的行为。模型自行读取源码并定位到该分支跳过了空闲等待，随后用工具将其改为 `round.idle = true`，让循环正常进入释放许可后的等待逻辑。

The demo reproduces the historical bug in an isolated copy of the current Worker source. SimpleCLI runs with a real model through Magpie and edits the faulty branch. An independent Java check compiled against the existing application JAR verifies the modified source with the same SQLite-backed task manager before and after the edit.

| Linux regression check | Before | After |
| --- | ---: | ---: |
| Empty claims in 5 seconds | 73,812 | 16 |
| Enqueue-to-run check | PASS | PASS |
| Idle regression (limit: 25 claims) | FAIL | PASS |

动图按 Linux 终端实录、实际补丁和独立测试结果重排。Simi 使用终端的像素帧，工具调用合并展示，输入、状态说明和等待时间经过剪辑。模型完成修改后，外部脚本才开始复测。空领取次数受机器负载影响，99.98% 是这两个采样窗口的计数降幅。

The GIF condenses a recorded Linux session with the CLI sprite frames, grouped tool calls, edited captions and independent check results. The model finished editing before the external check ran. Counts vary with machine load.

```diff
 if (claim == null) {
-    continue;
+    round.idle = true;
 }
```

## 复现 Worker 回归检查 / Replay the Worker check

从仓库根目录运行，需要 JDK 17+、Maven 和 Python 3.9+。脚本在临时目录中生成带有旧缺陷的源码副本，再编译当前源码。两次运行使用相同的 [IdleCheck.java](demo/IdleCheck.java)，无需模型密钥。Windows 可将 `python3` 换为 `py -3`。

Run from the repository root with JDK 17+, Maven and Python 3.9+. The [script](demo/replay.py) compiles a temporary copy with the old bug and the current source against the same JAR. No model calls are required.

```sh
mvn -pl simple-coding-agent -am package -DskipTests
python3 docs/demo/replay.py
```

预热 1 秒后采样 5 秒。第一轮预期触发 `AssertionError: idle worker regression`，第二轮应打印 `PASS`。两轮都要求任务入队后 2 秒内开始执行。脚本在复现失败或修复后未达标时返回非零退出码。

The first run should exceed 25 empty claims and report an assertion error. The second must record 1–25 claims in five seconds. Both must start an enqueued task within two seconds. A successful replay exits with code 0.

<a id="cache-demo"></a>

## 会话树与工作区恢复 / Session tree and workspace restore

在临时项目中，沿用 [TreeCommandHandlerTest](../simple-coding-agent/src/test/java/com/simplecli/cli/TreeCommandHandlerTest.java) 的测试方式，通过固定模型响应创建缓存配置的两个分支。演示运行了项目的 `TreeCommandHandler` 和 `WorkspaceRestoreService`，并从本地终端读取 `yes`。动图按这次终端记录重新排版，简化提示和等待时间。顶部双栏和 Simi 动作是演示标注。节点 ID 仅适用于本次会话。

The demo used scripted model responses to set up two branches in a temporary project. The actual command handlers switched the conversation and restored files after a local terminal confirmation. The GIF condenses the transcript and adds a status comparison and animated mascot.

| 操作 / Step | 对话 / Conversation | 磁盘 / cache.properties |
| --- | --- | --- |
| `/tree` | Caffeine · `8cbe6c22` | `cache=caffeine` |
| `/switch 42a76a55` | Redis · `42a76a55` | `cache=caffeine` |
| `/switch 42a76a55 --workspace` 预览 | Redis | `cache=caffeine` |
| `yes` | Redis | `cache=redis` |

恢复后读取 `redis.conf` 得到 `port 6379`，并确认 `caffeine.conf` 已删除。再次查看会话树，两个分支仍位于 `30922bc3` 下。可以运行下面的离线测试验证双向恢复与手工修改冲突保护。测试使用临时文件和固定响应。

Run this related offline regression for bidirectional restore and conflict protection. It uses its own temporary files and generated node IDs.

```sh
mvn -pl simple-coding-agent -am test "-DskipTests=false" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dtest=TreeCommandHandlerTest#demoTempProjectTreeABidirectionalSwitchAndConflictRejection"
```

<a id="tool-scheduling"></a>

## 工具并发调度 / Tool scheduling

两支英文动图根据 2026-12-27 本地测试结果制作。输入、进度条和 Simi 动作是回放标注。时长以测试报告为准。以下命令在仓库根目录执行。

Both GIFs visualize local test results. Typing, indicators and Simi's movements are illustrative. Run the commands from the repository root.

| Windows local I/O · 5 warm-ups + 30 samples each | Median | P95 | Peak concurrent writes | Errors |
| --- | ---: | ---: | ---: | ---: |
| 20 independent files | 111 ms | 128 ms | 4 | 0 |
| 20 ordered edits to one file | 142 ms | 172 ms | 1 | 0 |

[基准测试](../simple-coding-agent/src/test/java/com/simplecli/tool/ToolConcurrencyBenchmarkTest.java) 在真实文件写入临界区记录峰值，每批结束后核对内容。两行工作负载不同。首页的 179 → 62 ms 来自[此前同一工作负载的版本对照](architecture/tool-concurrency-report.md)。本轮调度与顺序检查 14 项、写入基准 2 项均通过。

The two rows measure different workloads on the current implementation. The earlier 179 → 62 ms comparison measured the same workload across versions. Timing varies with system load.

```sh
mvn -pl simple-coding-agent -am test "-DskipTests=false" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dtest=WriteBatchConcurrencyTest,ToolParallelCorrectnessTest,ToolConcurrencyBenchmarkTest#scenario1TwentyIndependentFileWrites+scenario2SameFileTwentySequentialEdits" "-Dsimplecli.tool.benchmark=true" "-Dsimplecli.tool.benchmark.impl=demo"
```

<a id="context-compaction"></a>

## 上下文压缩 / Context compaction

[离线测试](../simple-eval/src/test/java/com/simplecli/eval/context/ContextCompactionOfflineEvalTest.java) 使用固定模型响应和本地 Token 估算。5 组样例的工具调用关系及关键事实检查均通过，重复工具执行为 0。三个重试场景中，两个恢复成功，一个故意让模型重试失败，确认系统停止重试并报告错误。

The test uses a deterministic model stub and estimated tokens. Two of three recovery cases succeeded. The last deliberately returned a model error on retry to verify bounded recovery.

| Fixture | Before | After |
| --- | ---: | ---: |
| Threshold compaction | 17,816 | 5,367 |
| Long single turn | 17,871 | 7,925 |
| Overflow recovery | 5,311 | 4,905 |
| Truncated response | 5,311 | 4,905 |
| Forced retry failure | 5,311 | 4,905 |
| **Total** | **51,620** | **28,007 (−45.7%)** |

```sh
mvn -pl simple-eval -am test "-DskipTests=false" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dtest=ContextCompactionOfflineEvalTest"
```

See `simple-eval/target/context-compaction-offline-eval.json` for the full output.

## 此前演示归档 / Previous demo


此前的首页动图由两部分组成。

- **真实模型编程**：此前在隔离 Java 示例项目中通过 GLM-5.1 执行读文件、审批、编辑与两次测试。Shipping.java 的运费边界由 `total > 99` 改为 `total >= 99`。测试文件未改动，测试从 2/3 通过变为 3/3 通过。画面使用终端输出剪辑，缩短等待时间。
- **会话树、分支摘要及压缩**：在最新开发版本上运行离线测试，用实际节点 ID、文件恢复结果和报告指标制作动画。摘要模型使用固定测试响应，无新增真实模型调用。

## Reproduce the offline checks

Archived run for the previous demo. The current GIF uses the [newer five-fixture run](#context-compaction).

From the repository root (JDK 17+ and Maven):

```sh
mvn -pl simple-eval -am test "-DskipTests=false" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dtest=TreeCommandHandlerTest,BranchSummarySwitchTest,SessionTreeProjectionTest,SessionTreeAcceptanceTest,SessionTreeWorkspaceIntegrationTest,WorkspaceRestoreFailureTest,WorkspaceRestoreSafetyTest,AutoCompactionManagerTest,CompactionSettingsTest,ToolParallelCorrectnessTest,ContextCompactionOfflineEvalTest"
```

The tree fixture prints the application tree and actual restoration results. The context evaluation writes `simple-eval/target/context-compaction-offline-eval.json`.

| Metric | Observed result |
| --- | ---: |
| Focused offline tests passed | 74/74 |
| Estimated input contexts (five fixtures) | 53,658 → 30,045 |
| Aggregate context reduction | 44.0% |
| Tool-call protocol integrity | 5/5 |
| Key facts retained | 5/5 |
| Duplicate tool executions | 0 |
| Recovery success | 2/3 (one intentionally failing scenario) |

这些数字是离线构造场景的本地 Token 估算，不能据此推出真实 API 费用、真实任务成功率或完整端到端性能。

The context numbers are deterministic estimates for the tested scenarios. The development source, commands and detailed mechanisms are available in [the session-tree guide](phase-24-session-tree-workspace-restore.md) and [context compaction](architecture/context-compaction-recovery.md).
