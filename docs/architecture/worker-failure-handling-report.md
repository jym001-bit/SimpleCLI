# 后台 Worker 异常处理与失败计数修复报告

日期：2026-12-23  
分支：`layered-refactor`  
开始时 HEAD：`283342bf20fc31d086acd8a23e2b5204de7950bc`

本轮基于当前磁盘工作区继续修改，保留了此前尚未提交的工作区恢复加固、待恢复目录统一检查、Worker 空闲等待和其他已有改动。没有切分支、重置、提交或推送 Git；没有调用真实模型、Docker 或正式评测。测试只使用临时目录、独立 SQLite 数据库和无副作用假任务。

## 1. 结论

任务书指出的两个原始问题均已用故障注入复现并修复：

1. **非预期 Worker 异常被静默吞掉并高速重试**：旧 `workerLoop` 最外层 `catch (Exception ignored)` 不记录准入、等待钩子、释放和收尾异常，也没有统一退避。改造前探针让空领取后的循环阶段持续抛 `RuntimeException`，600 ms 内执行了 **1338 次**领取/异常循环，既没有诊断日志，也没有基础设施失败计数。现在固定区分准入、领取、结果持久化、清理状态、许可释放和循环兜底六个阶段；异常按阶段限频、脱敏记录，并按 100/200/400/800/1000 ms 有界退避，一轮多阶段异常只等待一次。
2. **连续领取失败数与管理器累计失败数混用**：旧 `logClaimFailure` 自己递增管理器共享的 `claimFailures`，却把该累计值打印成“已连续失败”。改造前探针在同一 Worker 成功空领取（应清零连续数）后再次失败，第二条日志仍显示“已连续失败 2 次”，而正确值应是“当前 Worker 连续 1 次、管理器累计 2 次”。现在每个 `workerLoop` 保存自己的 `consecutiveClaimFailures`，正常 `claimNext` 返回（包括空领取）即清零；管理器另用 `AtomicLong` 累计所有 Worker 的领取异常，成功后不清零。日志显式同时输出两个口径。

任务结果持久化、清理确认和许可释放也按任务书核查并修复：任务正文只执行一次，结果写回只重试同一条件更新，不会为了写库失败重跑 runner；只有结果和清理都确认后才调用 `RootTaskScope.confirmStopped()`；票据释放失败不会重复 close，会暂停后续领取并给出固定诊断。

最终结果：

- 新增 `DurableTaskWorkerFailureTest`：F01–F13 共 **13 项**，最终连续运行 3 轮均为 **13/13 通过、0 失败、0 错误、0 跳过**；耗时分别为 15.32 s、14.79 s、16.01 s。
- 新测试 + 既有 Worker/空闲/恢复回归：**44 项，0 失败、0 错误、0 跳过**。
- 当前空闲性能仍保持：1 Worker 每 5 秒平均空领取 **16.4 次**，4 Worker 合计 **66.4 次**；本地唤醒中位数 9.82 ms（1 Worker）/ 6.89 ms（4 Worker），跨实例定时发现中位数 180.37 ms / 177.34 ms。
- `quick` 排除本机 4 个既有 TUI 平台失败类后：首次为 **1735 项，10 失败、29 错误、63 跳过**，失败/错误方法集合与上一轮恢复加固基线完全一致；最终复跑为 **11 失败、29 错误、63 跳过**，唯一多出的是此前已记录的随机 Memory 边界测试，随后单独整类复跑 **7/7 通过**。本轮新增的 13 项 Worker 故障测试全部通过，**没有新增 Worker 相关失败**。

## 2. 改造前复现

### 2.1 复现方式

为了避免无限循环，独立探针设置了 600 ms 有界观察窗口和显式 `close()`：

- 源码：`output/worker-failure/baseline-repro/RunOldWorkerFailureProbe.java`
- 输出：`output/worker-failure/before-repro.txt`
- 运行环境：Windows 11、JDK 23.0.2、Maven 3.9.14；环境与工作区状态由任务开始时的 `git status`、`git rev-parse HEAD`、`java -version`、`mvn -version` 记录。

### 2.2 连续数错误

探针序列：同一 Worker 领取失败 → 成功空领取（应清零连续数）→ 再次领取失败。为观察第二条日志，探针只通过反射重置旧实现的 30 秒限频时间，不修改失败计数。

旧日志：

```text
[后台任务] 领取任务异常（SQLException），已连续失败 1 次，将按退避间隔重试
[后台任务] 领取任务异常（SQLException），已连续失败 2 次，将按退避间隔重试
```

第二条把管理器累计值 2 错写成当前 Worker 连续值 2；成功空领取后正确连续值应为 1。探针由于恢复限频和 Worker 并发推进，关闭前累计读到 3 次，也进一步说明旧日志的“连续”不能代表单个 Worker 当前连续段。原始异常里的测试密文没有被打印，原有脱敏要求得到保留。

### 2.3 领取之外的持续异常被吞掉

在旧实现的“空领取后、开始等待前”钩子持续抛 `RuntimeException`：

```text
unexpectedLoop.hookCalls=1338
unexpectedLoop.claimAttempts=1338
unexpectedLoop.claimFailures=0
unexpectedLoop.diagnosticLog=false
```

600 ms 内 1338 次说明异常绕过 300 ms 空闲等待，进入高速循环；日志和计数都没有说明发生了什么。这不是 SQL 领取失败，所以旧的领取退避也不生效。

## 3. 修改文件

本轮只修改 Worker 异常处理及相关测试/说明：

- `simple-coding-agent/src/main/java/com/simplecli/runtime/task/DurableTaskManager.java`
- `simple-coding-agent/src/test/java/com/simplecli/runtime/task/DurableTaskWorkerFailureTest.java`（新增）
- `AGENTS.md`
- `README.md`
- `docs/agents-reference.md`
- `docs/architecture/worker-failure-handling-report.md`（本报告）

此前工作区里的恢复、分支摘要、待恢复目录和工具并行等文件均保留，没有还原或混写无关逻辑。

## 4. 统计定义与日志限频

### 4.1 三类口径

| 指标 | 存放位置 | 递增条件 | 清零条件 |
| --- | --- | --- | --- |
| `consecutiveClaimFailures` | 每个 `workerLoop` 的局部变量 | 本 Worker 的 `claimNext` 抛 `SQLException` 或 `RuntimeException` | 本 Worker 的 `claimNext` 正常返回，包括空领取；准入拒绝/等待不算领取 |
| 分阶段累计失败数 | 管理器的 `EnumMap<FailureStage, AtomicLong>` | 对应阶段每发生一次异常，只加一次 | 不清零；成功、日志限频、退避结束都不影响累计值；使用饱和递增避免溢出 |
| 分阶段日志数 | 管理器的 `EnumMap<FailureStage, AtomicLong>` | 实际输出一条该阶段日志 | 不清零；领取阶段的包内读取接口 `claimFailureLogCount()` 保留兼容 |

固定阶段 `FailureStage`：

- `ADMISSION`：准入判断、票据取得或 RunPermit 构造；
- `CLAIM`：SQLite 领取事务及提交后连接恢复；
- `RESULT_PERSISTENCE`：runner 已结束后的结果条件写回与核验；
- `CLEANUP`：`cleanup_state` 写回；
- `PERMIT_RELEASE`：`RunPermit.close()` / 工作区票据释放；
- `LOOP_FALLBACK`：其他未预期的循环阶段 `RuntimeException`。

这是有限枚举，不按异常消息动态建立 Map，不会因不同错误文本无限增长。

### 4.2 日志格式和限频

日志限频使用可注入的单调纳秒时钟，生产默认 `System::nanoTime`。每个阶段独立保存上次输出时间：同阶段第一条可见，30 秒窗口内后续事件继续计数和退避但不刷屏；另一个阶段的第一条不会被领取日志压掉。

示例：

```text
[后台任务] 领取任务异常（SQLException），当前 Worker 连续失败 1 次，管理器累计领取失败 4 次，本次退避 100 ms（Worker #2）
```

只输出：固定阶段名、异常简单类名、稳定 Worker 编号、当前线程连续数、管理器累计数和本次退避。不会输出提示词、结果、异常原始消息、SQL 参数、令牌、文件正文或私有路径。F04 用假时钟跨过 30 秒窗口，不需要真实等待 30 秒。

## 5. 分阶段异常处理

### 5.1 Worker 一轮时序

```mermaid
sequenceDiagram
    participant W as Worker #N
    participant A as 准入/RunPermit
    participant DB as SQLite
    participant R as runner
    participant C as 结果与清理
    participant L as 分阶段计数/日志

    W->>W: 记录 notificationVersion
    W->>A: acquireRunPermit(300)
    alt 正常拒绝（检查中/PENDING/恢复中）
        A-->>W: null，有界等待后重查，不算失败
    else 准入意外异常
        A-->>W: RuntimeException
        W->>L: ADMISSION 累计、限频日志、100→1000ms 退避
        Note over W: 未确认准入，不查库、不执行任务
    else 获得许可
        W->>DB: claimNext(scope)
        alt 领取异常
            DB-->>W: SQLException/RuntimeException
            W->>L: 本 Worker 连续数 + 管理器 CLAIM 累计
        else 正常空领取
            DB-->>W: null
            W->>W: 连续领取失败清零；归还许可后进入 300ms 空闲等待
        else 领取到任务
            DB-->>W: task + owner + execution
            W->>R: runner.run(prompt)，只调用一次
            alt 业务异常/取消
                R-->>W: 形成 FAILED/CANCELED 结果，不计基础设施失败
            else 正常结果
                R-->>W: ExecutionOutcome
            end
            W->>C: 按 taskId + owner + execution 条件写终态
            alt 写回异常或写后报告异常
                C-->>W: RESULT_PERSISTENCE
                W->>C: 最多重试同一条件更新；先读现有终态核验
                Note over W,C: 不再次调用 runner；不覆盖取消/完成/换归属行
            end
            W->>C: 写 STOPPED；结果未确认则写 INCOMPLETE
            alt 清理未确认
                C-->>W: CLEANUP 日志/累计；不 confirmStopped
            else 结果和清理都确认
                W->>W: scope.confirmStopped()
            end
        end
    end
    W->>A: finally 中只 close 一次 RunPermit
    alt 票据释放失败
        A-->>W: PERMIT_RELEASE
        W->>A: 设置不可自动清除的暂停原因，不再放行新领取
    end
    Note over W,L: 一轮多个阶段失败只等待一次，取最大退避；close 可唤醒退避
```

### 5.2 准入和许可

- 正常准入拒绝仍是状态条件，不算异常；超时返回 `null`，不查库。
- 准入判断抛 `RuntimeException` 时，未确认准入，不进入 `claimNext`，按该 Worker 的 `ADMISSION` 连续段退避。
- 工作区票据已取得、`activeRuns` 已增加但 `RunPermit` 构造中途失败时，只回退本轮已增加的 `activeRuns`，不在未持有计数上做减法，并在锁外归还票据；未完成构造不增加 `permitGrants`。
- `RunPermit.close()` 先幂等标记已关闭并减少 `activeRuns`，随后释放工作区票据。若票据释放抛异常，不盲目再次 close；管理器设置固定暂停原因，使 `denialReason()` 和新任务拒绝都生效，避免工作区状态不可信时继续领取。

### 5.3 SQLite 领取

- 保留 100/200/400/800/1000 ms 的领取退避序列；SQL 与运行时领取异常交替仍属于同一连续段，每次只计一次、只计划一次退避。
- 事务提交前已经读取任务行和递增后的 `execution`；提交后不再调用可失败的 `find()` 来构造 Claim。
- 提交前异常统一尝试 rollback 和恢复 autoCommit，第二故障作为 suppressed exception（被抑制异常）附在原始异常上，不覆盖原始故障。
- 提交已经成功、但提交后连接恢复/读回等状态无法确认时，不创建 `runningTasks` 登记，不重新入队、不调用 runner。数据库行保持 RUNNING + 租约证据，当前进程不会持续续租；租约过期后由既有恢复协议处理。报告不会承诺进程崩溃和任意外部副作用下的严格 exactly-once（恰好一次）。

### 5.4 任务正文与结果持久化

- runner 的业务异常仍按原协议写 FAILED，任务级中断写 CANCELED；不计入 CLAIM 或其他基础设施失败。
- runner 返回后先保存内存中的目标状态/正文/原因，之后的写库异常不再回到业务异常 catch，不会把“结果写库失败”误当成“runner 失败”。
- 结果写回最多尝试两次同一条件更新；每次都按 task id、owner、execution 和当前状态限制。更新 0 行时重新读现有行：已有终态视为已确认，仍非终态则诊断归属/代次变化；不会覆盖已取消、已完成或已被其他执行代次接管的行。
- “写入成功后钩子报错”的测试中，第二次核验看到 COMPLETED，结果保持成功，不会改成 FAILED；runner 副作用计数始终为 1。

### 5.5 清理与 `confirmStopped`

- 结果确认后写 `STOPPED`；结果无法确认时写 `INCOMPLETE`。清理写库失败单独计入 `CLEANUP`，不会掩盖结果持久化故障。
- 只有结果和清理状态都确认后才调用 `scope.confirmStopped()`。清理失败时取消方最多等待原有 2 秒，随后尝试保留 INCOMPLETE；仍失败就继续保持明确的未确认状态和诊断，不谎报“已清理”。
- 无论清理是否成功，都移除 `runningTasks` 登记，避免续租线程继续给一个已经没有执行线程的任务续租。
- 任务级中断在收尾后清掉，不污染同一 Worker 后续独立任务；Worker 自身等待被中断时恢复中断标志并退出。

## 6. F01–F13 验收映射

测试类：`simple-coding-agent/src/test/java/com/simplecli/runtime/task/DurableTaskWorkerFailureTest.java`

| 编号 | 测试方法 | 关键断言 |
| --- | --- | --- |
| F01 | `f01ConsecutiveAndCumulativeClaimCountersAreIndependent` | 精确注入失败、失败、成功空领取、失败；结构化事件连续数 1/2/1、累计 1/2/3、退避 100/200/100 ms |
| F02 | `f02SuccessfulTaskResetsConsecutiveButKeepsCumulative` | 精确注入失败→成功领取并执行→成功空领取→失败；新连续段为 1、累计为 2，任务只执行一次 |
| F03 | `f03TwoWorkersCountersDoNotCrossPollute` | 两个稳定编号 Worker 交错；Worker #1 连续 1/2，Worker #2 首次为 1；累计包含全部实际异常，不依赖日志输出顺序 |
| F04 | `f04StageRateLimitingAndSanitizedLog` | 假时钟验证 30 秒内领取日志仅一条、跨窗口再次可见；准入阶段第一条不受领取限频影响；日志不含任务密文和异常原文 |
| F05 | `f05AdmissionFailuresBackOffWithoutBusyPolling` | 准入连续异常期间 claim 次数不增长、任务不执行；间隔至少约 100/200 ms；恢复后完成一次 |
| F06 | `f06MixedClaimFailuresAlternateAndCap` | SQLException/RuntimeException 交替属于同一连续段；序列 100/200/400/800/1000/1000 ms；累计恰为 6，许可发放/关闭一致 |
| F07 | `f07BusinessFailureIsNotClaimFailureAndNextTaskRuns` | 业务异常任务 FAILED，下一任务 COMPLETED；正文各执行一次；领取/持久化/清理基础设施计数为 0 |
| F08 | `f08SideEffectCountedOnceAndResultNotFlipped` | 写回前失败一次后同条件重试成功；写回成功后报错再核验终态；两种情况下副作用各为 1，COMPLETED 不被改成 FAILED |
| F09 | `f09CleanupFailureWithCancelAndCloseIsBounded` | 清理写库持续失败时取消和关闭均有界；取消终态不被覆盖，清理失败可诊断，运行许可归还，无死锁 |
| F10 | `f10PermitReleaseFailureSuspendsAndPreservesPrimary` | RunPermit 构造中途失败回退 activeRuns 并归还票据；领取与票据释放同时失败均可定位；释放不重复，许可计数一致，管理器暂停新领取/新入队 |
| F11 | `f11PostCommitReadFailureLeavesNoPhantomRun` | 领取提交后异常保留 RUNNING/租约证据；runner 未执行，`runningTasks` 无幽灵登记，手动续租检查不续租，不以新代次立即重复执行 |
| F12 | `f12CloseDuringIdleBackoffAndTaskExecution` | 空闲与退避 close 均小于 1 秒；执行中 close 有界并写 CANCELED；关闭后不再领取新任务，Worker 线程退出 |
| F13 | `f13IdleAndRecoveryProtectionsStillHold` | 1.5 秒内按约 300 ms 周期复查；本地入队及时唤醒；恢复阻塞期 claim 不增长；另一未启动实例写同库后主管理器有界发现 |

开发首轮 `first-run.log` 执行 13 项时出现 5 失败、1 错误，暴露了测试中的竞态假设和提交后不确定状态的错误期望；随后改为精确注入序列、用新连接核对 close 后状态，并把 F11 的正确边界固定为“保留 RUNNING/租约证据而不是擅自重领”。最终三轮不是挑选一次成功，详见第 7 节。

## 7. 测试与数据

### 7.1 既有回归

命令：

```bash
mvn test "-Dtest=DurableTaskManagerTest,DurableTaskIdleTest,TaskWorkspaceAdmissionTest,WorkspaceRecoveryHardeningTest" "-DskipTests=false" "-Dsurefire.failIfNoSpecifiedTests=false"
```

结果：**31 项，0 失败、0 错误、0 跳过，BUILD SUCCESS**。日志：`output/worker-failure/existing-regression.log`。

### 7.2 新故障测试连续三轮

命令每轮相同：

```bash
mvn test -pl simple-coding-agent "-Dtest=DurableTaskWorkerFailureTest" \
  "-DskipTests=false" "-Dsurefire.failIfNoSpecifiedTests=false"
```

| 轮次 | 测试数 | 失败 | 错误 | 跳过 | 日志 |
| --- | ---: | ---: | ---: | ---: | --- |
| 1 | 13 | 0 | 0 | 0 | `output/worker-failure/fault-final-1.log` |
| 2 | 13 | 0 | 0 | 0 | `output/worker-failure/fault-final-2.log` |
| 3 | 13 | 0 | 0 | 0 | `output/worker-failure/fault-final-3.log` |

三轮最终日志耗时分别为 15.32 s、14.79 s、16.01 s。没有失败后只挑一次成功。

### 7.3 最终组合回归

命令：

```bash
mvn test "-Dtest=DurableTaskWorkerFailureTest,DurableTaskManagerTest,DurableTaskIdleTest,TaskWorkspaceAdmissionTest,WorkspaceRecoveryHardeningTest" \
  "-DskipTests=false" "-Dsurefire.failIfNoSpecifiedTests=false"
```

结果：**44 项，0 失败、0 错误、0 跳过，BUILD SUCCESS**。各类：TaskWorkspaceAdmission 2、DurableTaskIdle 9、DurableTaskManager 12、DurableTaskWorkerFailure 13、WorkspaceRecoveryHardening 8。日志：`output/worker-failure/after-targeted-final.log`。

### 7.4 空闲性能与唤醒能力回归

复用上一轮独立基准 `DurableTaskIdleBenchmark`，同一机器/JDK、5 秒预热、5 个 5 秒窗口；性能实验仍不进入 CI，也没有增加绝对 CPU 断言。

| Worker | 空领取/5 秒均值（范围） | 目录检查/5 秒均值 | Worker CPU/5 秒均值 |
| ---: | ---: | ---: | ---: |
| 1 | 16.4（16–17） | 16.4 | 21.875 ms |
| 4 | 66.4（64–68，合计） | 66.4 | 65.625 ms（合计） |

延迟：

| Worker | 模式 | 样本 | 中位数 | P95 |
| ---: | --- | ---: | ---: | ---: |
| 1 | 本地通知 | 30 | 9.8224 ms | 21.8794 ms |
| 1 | 跨实例定时发现 | 15 | 180.3688 ms | 189.3947 ms |
| 4 | 本地通知 | 30 | 6.8886 ms | 9.7236 ms |
| 4 | 跨实例定时发现 | 15 | 177.3420 ms | 185.3465 ms |

查询量仍符合默认 300 ms 有界复查（1 Worker 约 16–17 次/5 秒，4 Worker 合计约 64–68 次），没有退回忙轮询。原始数据：`output/worker-failure/perf-idle-current.csv`、`perf-latency-raw-current.csv`、`perf-latency-summary-current.csv`、`perf-summary-current.txt`、`idle-performance-current.log`。

### 7.5 quick 回归与既有失败

规定命令：

```bash
mvn test -Pquick "-DskipTests=false"
```

本机仍在 `simple-tui` 被既有 JDK 23/Mockito 和 `TerminalMarkdownRendererTest` 平台问题中断：88 项中 1 失败、15 错误。与前两轮报告的本机基线相同，最终日志 `output/worker-failure/after-quick-final.log`（此前同结果在 `after-quick.log`）。

按相同基线方式排除 4 个已知 TUI 平台失败类后：

```bash
mvn test -Pquick "-DskipTests=false" \
  "-Dtest=!BottomStatusBarTest,!InlineActivityDisplayTest,!TerminalCapabilitiesTest,!TerminalMarkdownRendererTest" \
  "-Dsurefire.failIfNoSpecifiedTests=false" -fae
```

首次补跑（`after-quick-non-tui.log`）的 `simple-coding-agent` 结果为 **1735 项，10 失败、29 错误、63 跳过**；与 `output/workspace-recovery-hardening/after-quick-non-tui-2.log` 比较，归一化失败/错误方法集合均为 33 个且完全一致，新增/移除列表均为空。最终代码再跑一次（`after-quick-non-tui-final.log`）为 **1735 项，11 失败、29 错误、63 跳过**，唯一多出的仍是此前两轮报告已记录的随机测试 `MemoryCompressionBoundaryTest.memoryVariantsAppearOnceInContextAndNoCapFound`（随机 UUID 经数字掩码后偶发被冲突检测器拒绝，65 条只写入 64 条），与 Worker 代码无调用关系；单独重跑整类 7 项已 **7/7 通过**（`memory-flake-rerun-1.log`）。因此本轮 Worker 改动新增失败名单为空。测试总数从基线 1699 增加到 1735（此前待恢复目录/分支摘要等测试 + 本轮 13 项），跳过 +1 是上一轮已记录的 Windows 无符号链接权限用例。

上游失败使 Maven 跳过 `simple-eval`，按上一轮相同离线命令补跑：**1237 项，133 失败、600 错误、75 跳过**，与基线完全一致。本轮没有修改评测代码，也没有调用真实模型。日志：`output/worker-failure/after-quick-eval.log`。

## 8. 原始证据位置

- 改造前复现：`output/worker-failure/baseline-repro/RunOldWorkerFailureProbe.java`、`before-repro.txt`
- 开发首轮和修正过程：`first-run.log`、`second-run.log`、`f10-focused.log`
- 既有回归：`existing-regression.log`、`mid-idle-regression.log`
- 最终三轮故障测试：`fault-final-1.log`、`fault-final-2.log`、`fault-final-3.log`
- 最终组合回归：`after-targeted-final.log`
- quick：`after-quick.log`、`after-quick-final.log`、`after-quick-non-tui.log`、`after-quick-non-tui-final.log`、`memory-flake-rerun.log`、`memory-flake-rerun-1.log`、`after-quick-eval.log`
- 当前空闲性能：`perf-idle-current.csv`、`perf-latency-raw-current.csv`、`perf-latency-summary-current.csv`、`perf-summary-current.txt`、`idle-performance-current.log`
- 上一轮对照：`output/worker-idle/after-targeted.log`、`output/worker-idle/perf-idle-after.csv`、`output/workspace-recovery-hardening/after-quick-non-tui-2.log`

## 9. 剩余限制

1. **严格恰好一次不承诺**：SQLite 提交、进程崩溃和外部副作用没有共同事务。实现保证本次进程中不因结果写库异常再次调用 runner，并用 owner/execution 防止迟到写回；提交后状态无法确认时保留 RUNNING + 租约证据，不擅自重入队。但租约过期后的恢复仍可能在进程崩溃边界再次执行，需依赖任务自身幂等或人工核验。
2. **票据释放失败需要重启/人工处理**：Java 的 `AutoCloseable.close()` 抛异常时无法可靠判断资源是否部分释放，所以实现不盲目重试；管理器暂停新任务并保留诊断。当前没有“在线修复该票据并重新开放”的公共命令，重启后由工作区状态重新建立。
3. **清理写库持续失败不会伪造 STOPPED**：等待方保持原 2 秒上限，记录可能仍显示 RUNNING/CANCEL_REQUESTED，而内存执行登记已移除、防止继续续租。数据库恢复后需要租约恢复或人工检查；这是“如实未确认”，不是成功收尾。
4. **Error 不吞**：分阶段兜底只捕获 `RuntimeException`/SQL 异常，不捕获 `Error`（如 `OutOfMemoryError`）。这符合任务书“不捕获并吞掉 Error”；此时线程可终止，进程级监控/重启负责处理。
5. **日志是进程内限频**：每个管理器实例和阶段独立限频，多 JVM 各自会打印第一条；没有引入跨进程日志锁。累计数同样是当前管理器生命周期内统计，不写入数据库。
6. **平台范围**：本轮在 Windows 11 + JDK 23.0.2 实测。没有声称 Linux/macOS 全部通过；quick 中既有平台失败按方法名单对比，没有修改无关断言。

## 10. 最终状态

- 非预期异常静默/高速重试：**已复现、已修复**。
- Worker 连续失败与管理器累计失败混用：**已复现、已修复**。
- 结果持久化、清理确认、许可/票据释放：**已按条件更新、有限重试、阶段诊断和有界等待修复并覆盖故障测试**。
- 上一轮空闲等待性能和跨实例发现：**保留，当前实测未回退**。
- 上一轮工作区恢复准入、租约与任务恢复：**31 项既有回归及 44 项组合回归通过**。
- 新增失败：**无**（quick 失败/错误方法集合与基线完全一致）。
- Git：**未提交、未推送**。
