# 工具并发调度改造报告

日期：2026-12-21；实现基线：`layered-refactor` 分支、`78fe39a484f8d9581fb22f8f49f426fd6367947b`。开始时工作区已有未跟踪资料（`redundancy-cleanup-plan.md`、`sandbox-roadmap.md`、任务书及 `output/` 里的既有资料）；结束检查时还出现了 `simple-ai` 的模型/上下文文件和 `simple-coding-agent` 的上下文/记忆文件改动，**它们不在本任务范围内，本任务没有编辑或清理它们，也没有把它们归入本报告的交付文件**。开发与验证期间本任务**没有自动提交或推送 Git**；收口时按用户指示提交并推送到 `origin/layered-refactor`。整个过程**没有调用真实模型、Docker 或正式评测**；测试只在 JUnit 创建的临时项目目录执行工具，回滚测试只申请回滚使用的独占锁，未对用户项目执行真实恢复。Pi 固定版本 `3f5ab47` 的调用准备/顺序收集和逐资源依赖方式只作只读参考。

## 改了什么

- `ToolRegistry.executeTools` 保留单次调用直调及“批次里出现浏览器工具则整批串行”的原规则，混合批次交给新增的 `ToolExecutionScheduler`（按输入顺序把调用切成几段的调度器）。连续只读段沿用原并行方式；只有路径可解析、参数有效、确认无需审批的**内置** `write_file` / `edit_file` 才进入连续写段；命令、建项目、MCP、回滚、记忆写入、未知工具和无法确认安全的写入仍逐个串行，段之间绝不重叠。写操作**没有**加入 `PARALLEL_SAFE_TOOLS` 只读名单。
- `ToolAccessResolver`（写入目标识别器）复用 `PathGuard.resolveSafe`（工作区路径检查）与 `WriteCoordinator`（文件写入协调器）的文件锁键规则，在准备时不创建目录或文件。相对路径、Windows 大小写和已存在的软链别名归并；文件/目录祖先关系使用真实路径分量比较。工作区或路径身份在准备后变化时拒绝沿用原批次授权；实际执行时原有参数校验与路径检查仍照常进行。
- 写段在一个协调线程按顺序登记依赖。同文件以及祖先/后代调用等前一调用**真正退出**才启动，独立文件最多 4 个同时执行；失败也会唤醒后继，结果按原索引与原 `toolCallId` 返回。执行器每段创建、队列容量 256，满时逐项明确报告“队列已满”，不丢结果。不让工作线程在池里等待前置工作线程。
- V2 让协调线程在**整个写段**依次持有工作区读锁、JVM 内跨进程锁协调锁和 `.simplecli/write.lock` 文件锁；工作线程拿到仅对本段工作区、明确文件、有效期开放的内部凭证，只再获取目标文件锁。所有已开始的写入、写后回调、审计和结果收集结束后，才由原获锁线程释放外层锁。锁文件不可用时退回旧的逐文件锁路径（同 JVM 串行），没有扩大跨进程保护范围。回滚继续通过工作区独占锁等待整个写段。
- 文件锁里仍重新读取、文本匹配、版本/冲突检查、写临时文件和原子替换；落盘前再检查取消、单调时钟截止时间、路径是否仍在原工作区。写后 diff 观察者和语言服务器诊断在各文件锁内完成，跨文件回调用单独锁串行，前后内容按每次修改单独捕获；回调失败不重放文件写入。**写后回调中嵌套写入/回滚会立即拒绝**，避免回调等待被外层批次持有的锁。
- 原取消令牌和修订参数复核策略逐任务安装、在 `finally` 恢复。截止后未开始的任务不落盘；已经开始的工具等待实际退出才报告真实结果和释放锁。协调线程被中断时禁止新任务、打断等待者并等待已开始任务退出；单次写入的原子替换一旦开始则不自动撤销或重试。`write_file` 原来以“写入文件失败”文本返回却被错误标为成功/`allow` 审计的路径，现标为工具失败并写 `error` 审计，文本仍保留。
- `HitlToolRegistry`（人工确认工具入口）：真实 CLI 的 auto 模式可进入写段，ask 模式因可能确认/改参而走原串行入口。如果模式在批次准备后变为需审批，批次内直接拒绝该调用而**不在外层锁内弹框**。`WechatToolRegistry`（微信入口）逐次保留原渠道决策；未知子类默认保守串行。
- 2026-12-22 按 Pi 的 `executeToolCallsParallel` 两阶段思路收口调度器：`ToolExecutionScheduler` 先对整批调用做只读 `prepare`（只读段 / 可确认无审批的内置写段 / 串行屏障，不进入审批、命令、MCP 或工具执行入口），再按原输入顺序切段执行，结果按原始索引回填；写段依赖由独立的 `DependencyPlanner` 按输入顺序计算（每个资源记住最后一次写入，冲突资源等待其真正完成），与 Pi `file-mutation-queue` 的注册顺序语义一致。准备后工作区变化仍由原有的围栏和批次凭证检查 fail closed。该整理不改变锁、审批、取消和结果契约。
- 同日修复审查发现的两处写段时间预算缺口：`WriteCoordinator.openBatchPermit` 的工作区读锁、JVM 锁和跨进程 `write.lock`（改为带截止时间的 `tryLock` 轮询）以及 `withBatchFileLock` 的文件锁都受写段预算约束，等待回滚或其他 JVM 超过预算时整批返回 `timedOut` 结果且不落盘。`WriteCoordinator.writeAtomically` 在临时文件写完、原子替换前再次检查批次截止时间、取消和路径围栏；取消后清理临时文件且不替换目标文件。`beforeFileReplaceProbe` 只是测试观察点，生产默认 null。

锁的先后关系：协调线程持有“工作区读锁 → JVM `osLockGate` → 跨进程 `write.lock`”，工作线程只持有对应的“文件锁 → 必要时写后回调锁”；回滚的工作区写锁、创建项目及旧入口仍走原有协议。工作线程**不**重新申请协调线程持有的外层锁，也不会因排队的回滚拿不到工作区读锁。

## 逐阶段验证

| 阶段 | 证据与结果 |
| --- | --- |
| A 基线 | `output/tool-concurrency/baseline-regression.log`：65 个测试，1 个错误，5 个已跳过；唯一错误 `ToolRegistryTest.commandSandboxBuildsEscapedSeatbeltProfileAndDirectArgv` 是本机 Windows 对含双引号的 macOS Seatbelt 路径抛 `InvalidPath`，在代码改动前已发生。观察点加入后失败**名单相同**。`phase-a-exposing-test-red.log`：同步点已在真实文件锁临界区，两个不同文件仍只有峰值 1，预期失败；同文件对照通过。4 组基线性能全部 30 条样本、0 错误。 |
| B 仅上层调度（V1） | `phase-b-regression.log`：83 个测试，仅上述同一个已有错误；不同文件真实写入临界区仍被旧跨进程锁串行，四场景峰值都为 1。`phase-b-benchmark-v1.log`：每组 30 条样本、0 错误。此时**尚未**实现真实并行落盘。 |
| C 批次外层锁（V2） | `phase-c-regression.log`：两个不同文件的真实写入临界区同步点从预期红变绿；其余仍只有同一个已有错误。 `phase-c-benchmark-v2.log` 是初次 V2 样本，`final-benchmark-v2.log` 是完成安全检查后的最终样本（下表采用最终样本）。 |
| D 安全、取消与回归 | `final-acceptance.log`：24 个验收测试，0 失败/错误、1 个平台跳过（Windows 缺创建软链权限）。`final-full-selected-regression.log`：213 个所选测试，0 断言失败、1 个**与基线同名**的 Windows 环境错误、6 个跳过（旧组 5 个 + 软链 1 个）。包含现有的 `ConcurrentEditRegressionTest` 7 个、`PlanExecuteAgentTest` 16 个、`AgentOrchestratorTest` 16 个、`TurnToolPolicyTest` 38 个等。`phase-d-quick-regression.log`：`mvn test -Pquick -DskipTests=false` 在 `simple-tui` 模块的既有 JDK 23/Mockito 终端 mock 错误 15 个和 `TerminalMarkdownRendererTest` 宽度断言失败 1 个处停止，应用模块未被该命令执行；因此**不能**称 quick 全绿或把它当成本任务新增失败。 |
| E Pi 式两阶段整理 | 2026-12-22 点名运行 `DependencyPlannerTest`（5 个）、`ToolExecutionSchedulerTest`（5 个）及原有 `WriteBatchConcurrencyTest`、`WriteBatchSafetyTest`、`WriteBatchProcessLockTest`：35 个测试，0 失败/错误、1 个平台跳过（软链）；所选回归 `ToolRegistryTest`、`CodeSearchGoldenSetTest`、`ApprovalPolicyTest`、`ConcurrentEditRegressionTest`、`TurnToolPolicyTest`、`PlanExecuteAgentTest`、`AgentOrchestratorTest` 共 142 个，0 断言失败、1 个与基线同名的 Windows 环境错误、5 个跳过。 |

测试具体覆盖：独立文件在真实临界区同时到达、峰值不超过 4（20 独立写入样本实测峰值 4）；同文件连续编辑 A→B→C、失败不堵塞后继；相对路径和不存在的目标、Windows 大小写别名、祖先与后代文件冲突（非字符串前缀）、软链（本机因无权限跳过，`PathGuardTest` 原有安全测试仍通过）；A1 暂停时 B1 开始；读写与命令屏障、浏览器整批串行；生产 CLI auto 配置、ask 修改 B→A 以及拒绝、模式中途变更、微信限制、未知 MCP/参数错误、原 ID 和索引、`onPolicyToolResults` 观察及审计条数；依赖等待取消、协调线程中断、超时、执行器队列满时拒绝、回调失败与回调嵌套写入拒绝、锁文件不可用降级、后续批次仍能写入；回滚独占锁等待整个写段，以及**第二个真正的 JVM**竞争相同的 `write.lock`，确认写段期间不可得、结束后可得。所有等待/子进程都设界限并在 `finally` 释放。

## 离线性能数据（真实本地文件系统，不是模型端到端耗时）

环境：Windows 11、Oracle JDK 23.0.2、Maven 3.9.14、默认并行度 4；三组都使用同一性能测试入口、普通 `ToolRegistry`（不弹人工确认）、默认诊断与审计设置、约 1KB 文件内容、同机本地文件系统。每组每场景先预热 5 次、再测 30 次，文件初始化/恢复与逐轮内容核对均在计时区间外；混合场景包含本机 Shell `echo`（进程启动时间计入），无真实模型、无模拟延迟。耗时记录单位为**整数毫秒**。全部 12 份原始 CSV 在 `output/tool-concurrency/samples/`（`baseline-*.csv`、`v1-*.csv`、`v2-*.csv`，每份首行为峰值/错误数，后面 30 行样本）。对应运行日志：`phase-a-benchmark-baseline.log`、`phase-b-benchmark-v1.log`、`final-benchmark-v2.log`。P95 为排序后第 29 个样本（共 30 个）。

| 场景 | 基线中位数 / P95 | V1 中位数 / P95 | V2 中位数 / P95 | 实际写入临界区峰值（基线 / V1 / V2） | 错误数（各组） |
| --- | ---: | ---: | ---: | ---: | ---: |
| 20 次独立文件写入 | 179 / 206 ms | 86 / 206 ms | **62 / 69 ms** | 1 / 1 / **4** | 0 / 0 / 0 |
| 同一文件 20 次顺序编辑 | 93 / 187 ms | 97 / 112 ms | 92 / 116 ms | 1 / 1 / 1 | 0 / 0 / 0 |
| 5 个文件各编辑 4 次 | 137 / 176 ms | 87 / 122 ms | **58 / 76 ms** | 1 / 1 / **4** | 0 / 0 / 0 |
| 读写混合且包含串行命令屏障 | 451 / 482 ms | 495 / 978 ms | 405 / 441 ms | 1 / 1 / 2 | 0 / 0 / 0 |

独立写入的本轮中位数比基线降低 `(179−62)/179 = 65.4%`，5 文件各 4 次编辑降低 `(137−58)/137 = 57.7%`。同文件只有 `(93−92)/93 = 1.1%`，不能宣称加速；混合命令场景由 Shell 启动、缓存及系统负载主导，曾在 V2 初次测量得到 846/957 ms，最终测量为 405/441 ms，**波动很大**，不能据此做稳定的性能承诺。V1 只允许在上层并发提交写入任务，临界区峰值仍为 1，因此不能把它的耗时变化称为真实并行落盘；V2 的临界区同步点和峰值 4 才证明了这一点。此数据仅代表本机离线批次，不外推到真实模型调用、正式评测或端到端交互响应。

## 复跑方式

在仓库根目录，每次只跑一个 Maven；点名测试必须同时开启测试并允许其他模块没有匹配项：

```bash
mvn test "-Dtest=WriteBatchConcurrencyTest,WriteBatchSafetyTest,WriteBatchProcessLockTest" "-DskipTests=false" "-Dsurefire.failIfNoSpecifiedTests=false"
mvn test "-Dtest=ToolRegistryTest,CodeSearchGoldenSetTest,ApprovalPolicyTest,ConcurrentEditRegressionTest,TurnToolPolicyTest,PlanExecuteAgentTest,AgentOrchestratorTest" "-DskipTests=false" "-Dsurefire.failIfNoSpecifiedTests=false"
mvn test -Pquick "-DskipTests=false"
mvn test "-Dtest=ToolConcurrencyBenchmarkTest" "-DskipTests=false" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dsimplecli.tool.benchmark=true" "-Dsimplecli.tool.benchmark.impl=v2" "-Dsimplecli.tool.benchmark.out=D:/pailcli/simplecli-main/output/tool-concurrency/samples"
git diff --check
```

性能测试中的 `impl` **只是样本文件标签**，不是切换实现的开关；基线、V1、V2 是在对应阶段分别执行同一测试获得的，当前源码只保留最终 V2，不应在当前代码上改标签就声称重现旧版本性能。临界区观察点只在测试内安装，生产默认关闭；性能测试须显式 `-Dsimplecli.tool.benchmark=true` 才执行，否则按 JUnit assumption 跳过。数据目录 `output/` 为本地证据，不提交构建产物或用户配置。

## 已知边界与交付

- 本机无创建符号链接的权限，软链并发用例被 JUnit 标为跳过；在有权限的机器重跑 `WriteBatchSafetyTest.symlinkAliasUsesTheSameResourceAndNeverEscapesWorkspace`。Windows 大小写路径、普通路径和不存在目标的独立用例已通过。没有执行真实模型、Docker、正式榜单或用户项目的快照回滚。
- 锁文件不可用时原有协议本来就只能保障同 JVM 互斥，不能声称跨进程互斥；本改造检测到后直接退回该旧路径。外部编辑器不持有本项目协作锁，仍依赖原来的精确文本匹配，不提供跨进程事务或对不协作写者的原子隔离。
- 工作线程已经开始原子替换时，请求取消/超时会等待它退出，可能出现**部分成功**：逐项报告真实结果，不整批回滚。若外部磁盘调用长时间卡住，优先等正在进行的写入体退出以防止提前释放锁；不存在强杀正在写磁盘的保证。
- 基线的 Windows Seatbelt 用例环境错误及 quick 阶段的 `simple-tui` 测试错误未修改无关代码；未获得 quick 全绿。混合场景波动大、没有模型端到端测量。未来若要扩展到 `create_project`、第三方插件、跨 Agent 全局图或多文件事务，需另行设计权限和锁协议，本任务未扩展。

**本次涉及的文件**：`ToolRegistry.java`、`ToolExecutionScheduler.java`、`ToolAccessResolver.java`、`DependencyPlanner.java`、`WriteCoordinator.java`、`FileTools.java`、`HitlToolRegistry.java`、`WechatToolRegistry.java`；新增 `WriteBatchConcurrencyTest.java`、`WriteBatchSafetyTest.java`、`WriteBatchProcessLockTest.java`、`ToolConcurrencyBenchmarkTest.java`、`DependencyPlannerTest.java`、`ToolExecutionSchedulerTest.java`；同步更新 `AGENTS.md`、`README.md` 和本报告。未改 `simple-eval`。

**可写入简历的一句描述（只写已验证的贡献）**：在 Java Agent 工具链中实现最多 4 路、逐文件保序的批次写入调度，保持人工审批、回滚独占和跨 JVM 文件锁；通过真实临界区同步测试与 30 次/场景离线采样，验证独立文件写入中位耗时在本机从 179 ms 降至 62 ms（降低 65.4%），并保持混合批次结果顺序。
