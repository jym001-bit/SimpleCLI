# Master 合并回归报告

## 合并范围

将 `layered-refactor` 的 `8215b5f` 合并至 `master` 的 `c0466b4`。保留两条分支的 Git 历史和已有代码，解决中英文 README、两份参考文档及两份评测脚本的冲突。评测脚本采用 master 原有的版本，保留批次创建与断点续跑支持。自动合并保留 master 的嵌入模型配置和内置 frontend-design Skill（含原许可证）。

默认分支的快速开始使用普通 `git clone`，克隆后即可构建会话树、分支摘要、工作区恢复、动态压缩和有界溢出恢复。

## 快速回归

Windows 11、Microsoft OpenJDK 17.0.18、Maven 3.9.14。三个版本分别在独立 Git 工作树内执行以下命令。清除当前测试进程的模型密钥环境变量，保持真实摘要模型评测关闭。

```sh
mvn -B clean test -Pquick "-DskipTests=false" "-Dmaven.test.failure.ignore=true" "-Dsimplecli.test.context.live=false"
```

为收集全部模块的测试报告，开启 `maven.test.failure.ignore`。以下直接汇总 Surefire XML 的结果，不将 Maven 成功退出视作全套测试通过。

| 版本 | 测试总数 | 通过 | 失败 | 错误 | 跳过 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 原 master（c0466b4） | 2,820 | 1,968 | 146 | 600 | 106 |
| 原 layered-refactor（8215b5f） | 3,059 | 2,193 | 145 | 600 | 121 |
| 合并版本 | 3,060 | 2,194 | 145 | 600 | 121 |

以测试类名和方法名逐项比较失败及错误集合，合并版本相对于两条父分支均为 **0 个新增失败或错误**。相对于原 master，`MemoryCompressionBoundaryTest#memoryVariantsAppearOnceInContextAndNoCapFound` 恢复通过。

应用模块由原 master 的 1,423 项扩展为 1,657 项，其中 1,599 项通过、12 项既有失败、46 项跳过，0 错误。原 layered-refactor 的应用模块同样为 12 项失败、0 错误。应用模块的旧失败涉及工具提示词、Windows 图片路径、记忆、RAG 与命令沙箱。评测模块的历史失败和错误包括 POSIX 权限、受信任评测产物等环境与评测限制。当前快速回归仍有历史遗留问题，本次未修改这些无关测试。

额外检查：`evals/mutation-v2` 的 6 项 Python unittest 通过；`pack_release.py` Python 语法和 `receive_release.sh` Bash 语法检查通过。

## 核心功能严格回归

使用同一 JDK 17 环境，关闭失败忽略，执行以下定向测试。

```sh
mvn -B -pl simple-eval -am test "-DskipTests=false" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dtest=AgentExecutionKernelTest,ToolRegistryTest#shouldExecuteMultipleToolInvocationsInParallelAndKeepResultOrder,TreeCommandHandlerTest,BranchSummarySwitchTest,SessionTreeProjectionTest,CompactionSettingsTest,AutoCompactionManagerTest,ConversationHistoryDualSummaryTest,AgentContextRecoveryTest,ContextRecoveryControllerTest,ContextOverflowClassifierTest,ContextUsageTrackerTest,TurnCutPointFinderTest,ConversationHistoryCompactorTest,SessionMemoryCompactorTest,SessionTreeAcceptanceTest,SessionTreeWorkspaceIntegrationTest,WorkspaceRestoreFailureTest,WorkspaceRestoreSafetyTest,WorkspaceRecoveryHardeningTest,PendingDirectoryInspectorTest,SnapshotBindingTest,RecoveryCommandHardeningTest,SessionResumeTest,AgentSessionResumeTest,ToolParallelCorrectnessTest,DependencyPlannerTest,ToolExecutionSchedulerTest,WriteBatchSafetyTest,WriteBatchConcurrencyTest,WriteBatchProcessLockTest,MainInputNormalizationTest,CliCommandParserTest,CliStartupTest,SkillBuiltinExtractorTest,ContextCompactionOfflineEvalTest"
```

结果为 **316 项执行、314 项通过、2 项跳过、0 失败、0 错误，BUILD SUCCESS**。跳过项为 Windows 环境下的两个符号链接相关测试。包含会话分支和摘要、消息视图重放、快照恢复与冲突拒绝、写入并发安全、动态预算、轮次切割、双摘要及溢出重试。CI 同步扩充这些核心离线检查。

5 个确定性离线压缩场景的估算上下文 Token 合计从 53,658 降至 30,045（44.0%），关键事实保留与工具协议完整性均为 5/5，重复执行工具次数为 0。3 个溢出恢复尝试中 2 个成功，另一个为故意构造的恢复失败场景。

## 源码构建与实际 CLI

```sh
mvn -B -pl simple-coding-agent -am package -DskipTests=true
java -jar target/simplecli-1.0-SNAPSHOT.jar
```

构建成功。在隔离 Java 临时项目与独立配置目录中，用测试密钥和本机不可达模型地址启动实际 jar，确认启动标题为 SimpleCLI v16.2.0-rc.1，`/tree`、`/context`、`/compact`、`/exit` 均可以正常执行。空会话的手动压缩返回“当前没有需要压缩的历史上下文”。实际有历史及文件变更的场景由上面的定向测试验证。
