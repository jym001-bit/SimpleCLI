# SimpleCLI 后台 Worker 异常处理与失败计数修复任务书

## 给执行 Agent

请在 D:\pailcli\simplecli-main 完成以下两项代码修复、离线测试和交付报告。先看 AGENTS.md 和 docs/architecture/worker-idle-pending-directory-report.md，核对当前方法与工作区。以下是静态审查结果及拟实施方案，故障路径需要测试复现。

编写时 HEAD 为 283342b。**上一轮空闲等待和恢复加固仍在工作区**，DurableTaskManager.java 已修改，DurableTaskIdleTest.java 等文件尚未跟踪。使用当前磁盘版本，不要从 HEAD 还原。先记录 git status、现有测试和本轮涉及文件。保留其他修改，不切分支、不重置、不自动推送。只使用临时目录、独立 SQLite 数据库和无副作用的假任务，不启动真实模型、Docker 或正式评测。

目标一是让未预期的 Worker 异常可定位、可限频、不会导致高速重试或重复执行。目标二是让每个 Worker 的连续失败次数与整个管理器的累计次数各自准确。不要顺带拆分整个任务系统、修改数据库结构、调整任务路由或重做工作区恢复机制。

## 1. 先读现有调用链

主要文件是 simple-coding-agent/src/main/java/com/simplecli/runtime/task/DurableTaskManager.java。行号按当前版本，偏移时按方法名定位。

| 位置 | 当前行为与风险 |
| --- | --- |
| 约 289–350 行，RunPermit.close、acquireRunPermit | 运行许可涉及 activeRuns 与工作区票据。先取得许可再领取，等待前须归还。异常路径不得遗漏或双重释放 |
| 约 444–475 行，cancel | 取消先写终态，再等 scope.awaitStopped；等待超时会标记 INCOMPLETE。不能把清理写库失败当成已成功收尾 |
| 约 481–561 行，awaitIdle、awaitClaimFailureBackoff、logClaimFailure | 保留通知版本、300 ms 空闲等待、100–1000 ms 退避与 30 秒日志限频。现有日志将管理器共享累计计数 claimFailures 当成连续失败次数 |
| 约 562–618 行，workerLoop | 领取 SQLException 和 RuntimeException 已有退避。外层 catch (Exception ignored) 静默继续，准入、释放或收尾异常缺少诊断，持续异常路径可能快速循环 |
| 约 620–663 行，runClaimedTask | runner.run 与成功结果写库在同一个 try 内，写库异常可能进入业务失败分支。finally 中 updateCleanupState 抛错会跳过 confirmStopped 和中断状态处理 |
| 约 670–738 行，claimNext | 事务提交后注册 runningTasks，再调用 find 和恢复 autoCommit。检查提交后报错是否留下无人执行但持续续租的任务，不能将提交结果不确定简单当作未领取 |
| 约 775–850、997 行起 | 保留 owner、execution、终态条件更新与 close 的取消等待语义。另读 runtime/RootTaskScope.java 的确认协议 |

先用失败注入复现计数错误和一种领取之外的持续异常，记录改造前行为。对可能无限循环的实验设置触发次数上限、退出开关和测试超时。

## 2. 修复计数和日志

### 明确统计口径

| 指标 | 归属与重置 |
| --- | --- |
| consecutiveClaimFailures | 单个 workerLoop 的局部变量，只统计连续领取异常。每次 claimNext 正常返回即清零，包括空领取；准入拒绝和等待不算一次领取 |
| claimFailures | 单个管理器的 AtomicLong，汇总各线程领取异常，每次异常只加一次。成功、限频、退避结束均不清零 |
| claimFailureLogs | 只统计实际输出的领取异常日志条数。保留已有包内测试读取接口 |
| 其他阶段异常 | 与领取失败分开统计，至少区分准入、结果持久化、清理、许可释放及循环兜底。不要用业务失败次数计算基础设施退避 |

让 logClaimFailure 显式接收当前线程的连续次数，内部独立取得累计次数。推荐示例：

```text
[后台任务] 领取任务异常（SQLException），当前 Worker 连续失败 1 次，管理器累计领取失败 4 次，本次退避 100 ms
```

- 示例来自某个线程的第 1 次失败、管理器的第 4 次失败。多 Worker 默认线程名可能相同，若要区分线程，使用稳定的工作线程编号或线程 ID。不要打印提示词、结果、原始异常消息、SQL 参数、令牌、文件正文或私有路径。
- 限频按管理器和有限的阶段类别管理，领取阶段继续保持原 30 秒窗口。第一条可见，窗口内只累计事件；同阶段重复异常不能刷屏，其他阶段首次错误不能被领取日志压掉。不要按动态消息建立无限增长的 Map。
- 用单调时间源。可注入仅供日志测试的时钟，或提取包内日志限频逻辑，避免测试等待 30 秒。限频不改变实际退避、任务状态和失败次数。保留原有测试检查的“领取任务异常（SQLException）”及脱敏语义。

## 3. 修复异常处理

### 3.1 先区分能重试的动作

| 阶段 | 故障处理 |
| --- | --- |
| 准入判断、获取许可之前 | 正常拒绝按原条件等待。意外异常限频记录，未确认准入时不能查库或执行任务，进入有界退避 |
| 获取许可的中途 | 拿到票据后若构造许可失败，归还已取得资源。不要在尚未持有的计数上做减法 |
| SQLite 领取 | 保留现有连续失败退避。确保事务失败回滚、连接状态恢复，区分提交前失败和提交后确认异常 |
| 任务正文执行 | 业务失败按原协议记录 FAILED，取消保持 CANCELED。不能为了处理 Worker 异常重跑已经执行过的 runner |
| 结果持久化 | 与业务异常分开处理。若可能已经写入，先按任务 ID、归属、执行代次和现有终态核验。允许有限重试同一条件更新，不允许再次执行任务正文或覆盖已取消、已完成、已换归属的记录 |
| 清理与许可释放 | 保证每个已取得资源都有独立退出路径。清理状态写库失败必须留可诊断信息。不能用一次异常掩盖另一个阶段的原始故障 |
| 其他未预期 Exception | 记录阶段与异常类别，完成释放后退避再继续。中断与关闭优先退出，不捕获并吞掉 Error |

### 3.2 循环和退避

保留现有领取退避序列 100、200、400、800、1000 ms 封顶。对其他持续基础设施异常使用独立的退避状态。可按异常阶段记录连续次数，或在整个循环正常结束后统一复位。不能在领取成功时把稍后持续失败的清理阶段退避也清零。限制计数增长，避免位移或时长溢出。

建议顺序：取通知版本 → 准入 → 领取 → 有任务时执行一次 → 条件写回 → 收尾 → 释放许可 → 根据本轮结果选择立即继续、等待新任务或异常退避。一次异常只能触发一次计划退避，避免内外层重复计数和等待。不得在持有数据库事务、this、工作区票据或 admissionGate 时睡眠。保持 close 能主动唤醒等待，不能用普通入队通知持续冲掉故障退避。

区分循环等待被中断和运行中单任务取消。前者恢复中断标志并退出；后者沿用任务级取消协议，不能污染下一项独立任务。检查最后的清理动作抛错时，线程中断状态是否仍按原协议处理。

### 3.3 收尾一致性

- 现有 runClaimedTask 在写清理状态之前移除 runningTasks。核对 cancel、close、续租线程在这个窗口看到的状态。用受控同步点测试，不能仅把 confirmStopped 无条件搬进 finally。只有结果和清理已确认时才能发出原有的成功收尾信号。无法确认时保留 INCOMPLETE 或等价的明确未确认结果，同时保证等待方有界退出。
- 若领取提交后的可失败读回仅用于构造对象，优先在提交前完成必要读取。事务提交结果不确定时防止登记残留，不擅自重新入队。无法验证写入结果时如实报告，不能承诺进程崩溃后业务副作用恰好一次。
- 不在许可释放失败后盲目重复 close。区分已经减少 activeRuns 但票据仍未释放的情形。若工作区状态已不可信，应暂停受影响的继续领取并报告原因，避免错误放行。保留现有等待与恢复互斥。
- 首版只修复本调用链实际存在的异常窗口。测试注入点优先复用已有设施，必要时增加包内、实例级、默认无副作用的测试适配器。不要为了模拟异常在生产逻辑里引入全局开关。

## 4. 验收用例

推荐在原测试目录添加 DurableTaskWorkerFailureTest，保留 DurableTaskIdleTest 和 DurableTaskManagerTest。采用可控时钟、临时数据库、CountDownLatch 或条件等待，给等待设超时并在 finally 中关闭资源。若捕获 System.err，隔离并发用例并确保恢复。

| 编号 | 场景 | 必须断言 |
| --- | --- | --- |
| F01 | 同一 Worker 失败两次、成功空领取、再次失败 | 连续次数为 1、2、1，累计为 1、2、3；新一段从 100 ms 退避 |
| F02 | 失败后成功领取并执行任务，再失败 | 连续重新从 1 开始，累计保留，成功任务只执行一次 |
| F03 | 两个 Worker 受控交错失败 | 连续计数互不污染，累计等于实际异常数；不依赖日志行的打印顺序 |
| F04 | 同阶段 30 秒内重复失败，跨窗口后再失败 | 事件全部计数，日志限频；其他阶段首条可见。日志不含测试密文、任务正文及异常原文 |
| F05 | 准入连续抛 RuntimeException 后恢复 | 不执行任务、不忙轮询，退避逐步增加，恢复后能取到任务 |
| F06 | SQL 和运行时领取失败交替，再成功 | 无重复计数或双重退避，退避封顶，许可发放与归还一致 |
| F07 | runner 抛业务异常，下一任务正常 | 原任务进入正确终态，未误计为领取失败，不重放正文 |
| F08 | runner 已产生一次可观察副作用，写回前失败或写回成功后报错 | 副作用计数为 1；已成功结果不被改为失败，无法确认时有诊断 |
| F09 | 清理状态更新失败，同时取消或关闭 | 无死锁，等待有界，不谎报已持久化，不覆盖取消结果，许可不泄漏 |
| F10 | 释放阶段异常、两阶段同时出错 | 原始故障可定位，释放不重复，状态不可信时不放行新工作 |
| F11 | 领取提交后读回异常 | 不产生无人处理却持续续租的登记项，不以新代次重复执行已产生副作用的工作 |
| F12 | 空闲、退避和任务执行中分别关闭 | 退出及时，任务取消不影响其他 Worker，关闭后不再领取 |
| F13 | 上轮空闲和恢复保护回归 | 本地通知不丢失，默认 300 ms 空闲复查，阻塞期不领取，跨实例发现能力保留 |

F01、F03 不能只看累计数。通过受控时间跨过限频窗口或断言限频前的结构化事件，验证日志实际使用的连续数。持续异常测试记录单位时间尝试次数及退避序列，不能只看最终任务成功。

## 5. 复跑与交付

在仓库根目录用 PowerShell 运行，先跑已有测试留基线，再加新类。若类名变化同步改命令。核对 Surefire 实际执行数，防止筛选未命中。

```powershell
git status --short --branch
git rev-parse HEAD
java -version
mvn -version
mvn test "-Dtest=DurableTaskManagerTest,DurableTaskIdleTest,TaskWorkspaceAdmissionTest,WorkspaceRecoveryHardeningTest" "-DskipTests=false" "-Dsurefire.failIfNoSpecifiedTests=false"
mvn test "-Dtest=DurableTaskWorkerFailureTest,DurableTaskManagerTest,DurableTaskIdleTest,TaskWorkspaceAdmissionTest,WorkspaceRecoveryHardeningTest" "-DskipTests=false" "-Dsurefire.failIfNoSpecifiedTests=false"
mvn test -Pquick "-DskipTests=false"
git diff --check
git status --short
```

新故障测试连续运行至少 3 轮，保留每轮失败、跳过和耗时，不能只挑一次成功。quick 有既有平台问题时按方法名比较前后结果，上游中断时补跑受影响模块。不要为本任务修改无关失败断言。

交付 docs/architecture/worker-failure-handling-report.md。列明修复前复现证据、改动文件、日志样例、统计定义、异常处理时序、F01–F13 到测试方法的映射、复跑命令、实测结果、未覆盖边界。最后分别说明两个原始问题是否解决、是否引入新失败及仍需人工处理的状态。
