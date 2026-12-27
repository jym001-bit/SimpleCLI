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

小狐狸来自 Linux 伪终端实录，在模型思考、调用工具和任务完成时分别做眨眼歪耳、交替抬爪和跳一下的动作。动图整段使用同一套大字号终端排版，按实际工具调用、代码差异和独立回归结果重新排版，逐字输入与等待时间经过剪辑。回归测试由外部实验脚本执行，验收文件在模型修改前后保持一致。以上计数来自本次实验的两个采样窗口；空领取的绝对次数会随机器负载波动，修复后都远低于 25 的阈值。

The GIF uses the Simi mascot recorded from the Linux pseudo-terminal: it blinks and tilts its ears while thinking, alternates its paws while running tools, and hops when the response completes. One large-font terminal layout replays the recorded tool calls, actual diff and independent test results, with animated typing and condensed waits. The figures describe the isolated reproduction, using the same unmodified check and one five-second measurement before and after; the absolute busy-loop count varies with machine load.

```diff
 if (claim == null) {
-    continue;
+    round.idle = true;
 }
```

## 此前演示归档 / Previous demo


此前的首页动图由两部分组成。

- **真实模型编程**：此前在隔离 Java 示例项目中通过 GLM-5.1 执行读文件、审批、编辑与两次测试。Shipping.java 的运费边界由 `total > 99` 改为 `total >= 99`。测试文件未改动，测试从 2/3 通过变为 3/3 通过。画面使用终端输出剪辑，缩短等待时间。
- **会话树、分支摘要及压缩**：在最新开发版本上运行离线测试，用实际节点 ID、文件恢复结果和报告指标制作动画。摘要模型使用固定测试响应，无新增真实模型调用。

## Reproduce the offline checks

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
