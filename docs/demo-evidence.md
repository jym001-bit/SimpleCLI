# SimpleCLI 演示说明 / Demo evidence

首页动图由两部分组成。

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

The context numbers are deterministic estimates for the tested scenarios. The development source, commands and detailed mechanisms are available in [the session-tree guide](https://github.com/jym001-bit/SimpleCLI/blob/layered-refactor/docs/phase-24-session-tree-workspace-restore.md) and [context compaction](https://github.com/jym001-bit/SimpleCLI/blob/layered-refactor/docs/architecture/context-compaction-recovery.md).
