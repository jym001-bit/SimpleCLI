# 工作区恢复可靠性改造报告

> 任务书：`docs/architecture/workspace-recovery-hardening-task.md`
> 基线提交：`283342bf20fc31d086acd8a23e2b5204de7950bc`（工作分支 `layered-refactor`，工作区另含此前未提交的分支摘要与工具并发测试改动）
> 环境：Windows 11 + JDK 23.0.2 + Maven 3.9.14
> 约束：只用 `@TempDir` 临时项目、临时 `user.home`、独立任务数据库和私有备份目录；未调用真实模型、Docker 或正式评测；未提交、未推送、未重置工作区。

## 1. 结论

三项问题都已先复现再修复：

1. **扫描异常误放行**：旧代码在枚举待恢复记录目录失败时返回空列表，后续把空扫描当作 CLEAN，解除已有保护。基线复现测试在 `283342b` 上通过（3/3），直接证明旧行为会把目录枚举异常误判为可运行。
2. **恢复入口缺失、损坏记录误报已收尾**：旧代码没有面向普通终端的 `/recovery` 命令；损坏或不可读取的待恢复记录在撤销入口被当作“没有记录/已处于收尾状态”。同一基线复现测试证明旧代码会把损坏记录误报为已收尾。
3. **后台任务抢跑**：旧顺序在启动时先启动任务 Worker，再扫描工作区，Worker 可以在检查完成前领取任务并执行。基线复现测试证明旧 Worker 不等待任何工作区检查就能领取并执行任务；这是**可控测试复现的启动竞争**，不是已经发生的数据丢失事故。

改造后：

- 点名验收与回归：**149 项执行，0 失败、0 错误、1 跳过**（`WriteBatchSafetyTest` 原有平台跳过），见 `output/workspace-recovery-hardening/after-targeted-3.log`。
- 改造后新增的 15 个验收测试全部通过：`WorkspaceRecoveryHardeningTest` 8 项、`RecoveryCommandHardeningTest` 5 项、`TaskWorkspaceAdmissionTest` 2 项。
- `mvn test -Pquick "-DskipTests=false"` 的 simple-coding-agent 部分（按基线同款方式排除 4 个已知平台失败 TUI 类）改造前后均为 **10 失败、29 错误、62 跳过**，失败方法名单归一化后完全一致，**没有新增失败**；执行总数从 1674 增至 1699（新增验收测试及其他并行改动）。
- 保留现有工具并发调度、上下文压缩、树形会话和跨进程锁机制；没有修改默认全局 SQLite 任务库位置或任务路由，没有给模型增加任何恢复工具。

## 2. 改造前证据（真实复现与静态风险分开）

基线源码通过 `git archive 283342b` 解包到临时目录，复制 `output/workspace-recovery-hardening/baseline-repro/WorkspaceRecoveryHardeningBaselineTest.java` 后运行，日志 `output/workspace-recovery-hardening/baseline-reproduce.log`：

```
Tests run: 3, Failures: 0, Errors: 0, Skipped: 0 -- in com.simplecli.snapshot.WorkspaceRecoveryHardeningBaselineTest
BUILD SUCCESS
```

三个通过用例分别锁定旧行为：

| 基线用例 | 复现内容 | 性质 |
| --- | --- | --- |
| `directoryEnumerationFailureIsMistakenForCleanAndUnblocksWorkspace` | 待恢复目录枚举抛 IOException 后，旧实现返回空列表，`refreshPendingBlocked` 把保护清除 | 已实际复现 |
| `corruptedPendingRecordIsReportedAsAlreadySettledByUndoEntry` | 损坏的待恢复记录传给旧撤销入口，返回“没有待处理记录/已处于收尾状态”成功文本 | 已实际复现 |
| `backgroundWorkersClaimTasksWithoutWaitingForAnyWorkspaceCheck` | 旧 `DurableTaskManager.start()` 后 Worker 直接 `claimNext`，不需要先经过任何工作区扫描 | 已实际复现的调度顺序；任务书明确“不能写成已发生数据丢失” |

对应根因：

- `WorkspaceRestoreService.listPendingFiles` 吞掉目录枚举异常并返回空列表；调用方只凭列表是否为空或输出是否为空决定能否运行，没有 CLEAN/PENDING/FAILED 状态，也没有版本校验，较早的空扫描可能覆盖较新的阻塞。
- 单文件读取 `readPendingFile` 将损坏、格式错误、不存在统一返回 `null`，撤销入口分不清“已收尾”和“不可读取”；没有绑定记录和路径指纹的一次性确认对象。
- `InteractiveCliSession` 先启动 `DurableTaskManager` Worker，再运行启动扫描；`DurableTaskManager` 没有工作区准入条件、短期运行许可，也没有在领取前或新增任务前复核实际项目根的磁盘状态。
- 旧代码清理待恢复记录时先删备份再删记录；清理失败缺少诊断。`sourceOperationStatus` 对来源日志不可读返回 UNKNOWN，但撤销入口没有把 UNKNOWN 与确定未提交的 UNCOMMITTED 分开。

## 3. 实际改动

### 3.1 扫描异常处理与状态管理

涉及：`snapshot/WorkspaceRestoreService.java`、`snapshot/WorkspaceActivity.java`、`snapshot/WorkspaceActivityAccess.java`、`snapshot/SnapshotService.java`。

- 引入明确扫描状态 `CLEAN / PENDING / FAILED`、有效条目、未解决 ID 和诊断原因；完整复扫为 CLEAN 才解除保护。
- 目录和记录读取使用 `NOFOLLOW_LINKS` 属性，区分不存在、类型不符、不安全链接、权限/IO 失败、枚举中途的 `DirectoryIteratorException`、记录被替换、JSON 损坏、未知 schema、项目根不符、文件名/内部 ID 不符和来源状态 UNKNOWN。
- 有效记录与损坏记录混合时整体按 FAILED 处理，同时保留并展示健康条目；不自动删除、覆盖记录或显示记录正文。
- 清理已完成操作改为**先删待恢复记录，确认成功后才删私有备份**；删除失败返回可诊断原因，记录与备份保留，可重试。
- 扫描状态按版本号和阻塞代数提交：较早的空扫描不能覆盖较新的阻塞；扫描异常也能主动设置 FAILED 阻塞（即使之前为 CLEAN）。
- 来源状态区分 `COMMITTED / ABORTED / UNCOMMITTED / UNKNOWN / unknown:tail-truncated / unknown:record-commit-uncertain`；只有确认 UNCOMMITTED 且完整扫描非 FAILED、备份清单可信才允许受限撤销；已提交/已中止只做幂等清理；已知操作重复撤销幂等，陌生 ID 提示未找到。
- 待恢复记录确认对象 `UndoConfirmation` 绑定操作 ID、记录内容指纹、来源状态、备份位置和涉及路径当前指纹；等待用户时不持锁，进入恢复互斥、等待异步快照退出并取得跨进程独占锁后重读记录和路径指纹，任一变化整次取消。
- 新增测试故障注入点：扫描暂停、枚举前失败、枚举中途失败、清理记录失败、撤销逐个路径前中断；均只用于测试并随 `resetTestHooks` 清理。

### 3.2 `/recovery` 本地入口

涉及：`cli/RecoveryCommandHandler.java`（新增）、`cli/CliCommandParser.java`、`cli/InteractiveCliSession.java`、`cli/CliStatusDisplay.java`、`cli/SimpleCliCompleter.java`、`README.md`、`docs/phase-24-session-tree-workspace-restore.md`、`AGENTS.md`。

- `/recovery` 列出扫描状态、操作 ID、创建时间、来源/记录状态、影响文件数、备份可用性和下一步命令；`/recovery inspect <ID>` 只读展示来源、备份、逐路径分类和禁止操作原因，用相对路径且不打印正文/密钥；`/recovery undo <ID>` 先预览后本地确认；`/recovery rescan` 只核验和收尾已完成操作，不自动重做或撤销。
- 参数缺失/额外参数/非法 ID/路径分隔符/未知子命令都在本地输出用法，不进入模型；使用完整 operationId，不支持模糊匹配。
- 确认只接受本地终端明确输入 `yes`：无终端（确认回调为空）、取消、空输入、EOF、异常都按取消；不能通过 `--yes` 等命令参数、管道、模型 auto 或历史“全部批准”确认；微信、全屏、HTTP、后台没有撤销入口；`ToolRegistry` 不暴露任何恢复工具。
- 帮助、命令补全和启动警告同步更新为可复制的 `/recovery ...` 命令。

### 3.3 后台任务准入与运行互斥

涉及：`cli/InteractiveCliSession.java`、`cli/HeadlessTaskEntry.java`、`cli/WorkspaceRecoveryGate.java`、`runtime/task/DurableTaskManager.java`、`snapshot/WorkspaceActivity.java`、`snapshot/WorkspaceActivityAccess.java`、`snapshot/SnapshotService.java`。

- 本地 CLI 在启动扫描前先设置任务管理器检查中；扫描结论为 CLEAN 才打开准入。PENDING/FAILED 不退出 CLI，保持阻塞并给出 `/recovery` 提示。
- `DurableTaskManager` 增加可暂停、可唤醒的准入条件和短期运行许可：检查中、PENDING、FAILED、恢复中不 `claimNext`、不调用模型、不写文件；领取失败、无任务、取消、异常都归还许可，空闲 Worker 不占许可；恢复开始前等待已在跑任务真实结束。
- 保留 owner、`lease_until`、`execution` 校验；阻塞期间查询、取消和关闭正常；重复 `start()`/重扫不会重复建线程池，也不会重复执行。
- 工作区准入在判断进程内状态后，还会**只读复核磁盘待恢复目录**（不跟随链接、检查类型、捕获枚举中途失败，任何待恢复条目或无法确认都保守拒绝）；同一份判定用于后台领取、新增任务、无界面入口和破坏性操作锁内复核。其他 JVM 留下的待恢复文件无需本进程先扫到也会暂停新领取。
- `HeadlessTaskEntry.runHeadlessTask(prompt, client, projectRoot)` 在创建 Agent、发模型请求前按实际项目根检查磁盘未决状态；被拒时返回明确的 `EXECUTION_ERROR`，模型请求数为 0，且不在项目里写会话树事件。不同项目根各自判断、互不误阻塞。
- 旧 `/switch`、`/restore`、`revert_turn`、`/snapshot clean` 保留原有权限和定位语义；旧恢复与清理也增加磁盘待恢复记录复核。

## 4. R01–R15 验收场景对应

| 编号 | 测试方法 | 证据 |
| --- | --- | --- |
| R01 | `WorkspaceRecoveryHardeningTest.r01ScanDistinguishesAbsentEmptyAndValidPending` | 目录不存在/空目录 CLEAN，有效未决记录 PENDING |
| R02 | `WorkspaceRecoveryHardeningTest.r02ScanFailuresNeverClearProtection` | 枚举前拒绝、父目录类型不符、枚举中途 DirectoryIteratorException 均为 FAILED；已有保护不被空结果清除 |
| R03 | `WorkspaceRecoveryHardeningTest.r03MixedCorruptRecordsKeepHealthyEntriesAndEvidence` | 损坏 JSON、未知 schema、错误项目、ID 不符、有效与损坏混合：FAILED，健康条目可查看，记录和备份保留 |
| R04 | `WorkspaceRecoveryHardeningTest.r04UnknownSourceAndMissingBackupBlockUndo` | 来源日志缺失、`commit_uncertain`、备份缺失：撤销拒绝，文件字节与当前节点不变 |
| R05 | `RecoveryCommandHardeningTest.r05RecoveryParsingHelpCompletionAndInvalidArgumentsStayLocal` | 解析、帮助、补全、空参、额外参数、非法 ID、未知子命令本地处理；未经确认回调；模型工具不含恢复入口 |
| R06 | `RecoveryCommandHardeningTest.r06ListInspectCancelNoTerminalAndOldApprovalPerformZeroBusinessWrites` | 列表、详情、无终端、取消、`--yes`：项目文件/记录/备份/会话日志前后指纹一致，零写入 |
| R07 | `WorkspaceRecoveryHardeningTest.r07StalePreviewRejectedWhenFileOrRecordChanges` | 预览后改文件或改记录，锁内判定“预览已过期”，不应用旧确认 |
| R08 | `RecoveryCommandHardeningTest.r08RestartInspectConfirmUndoRestoresBytesRemovesCreatedAndIsIdempotent` | 中断后新会话执行 `/recovery undo`，本地 `yes` 确认：原始 UTF-8/CRLF 字节恢复、CREATE 路径移除、重复执行无副作用 |
| R09 | `WorkspaceRecoveryHardeningTest.r09CommittedAbortedAndMismatchSettlementRules` | 已提交/已中止且磁盘匹配时只清理；已提交但磁盘被改时保留证据且拒绝反向撤销 |
| R10 | `WorkspaceRecoveryHardeningTest.r10TwoPendingRecordsStayBlockedUntilAllSettled` | 两条待处理记录处理一条仍阻塞；第二条损坏 -> FAILED；修复 rescan -> PENDING；全部确认后 CLEAN 放行 |
| R11 | `TaskWorkspaceAdmissionTest.r11PreQueuedTasksWaitForScanAndRunOnceOnlyAfterClean` | 预置 SQLite 任务 + 暂停扫描，CLEAN/PENDING/FAILED 检查期间领取/模型/写入均为 0；仅 CLEAN（或修复后）执行一次 |
| R12 | `TaskWorkspaceAdmissionTest.r12WorkerDetectsNewPendingPausesClaimsAndResumesWithoutDuplicateStartup` | Worker 已启动后出现新待恢复记录：暂停新领取、查询/取消可用、重复 rescan/start 不新建线程池、恢复后执行一次不重复 |
| R13 | `RecoveryCommandHardeningTest.r13HeadlessGateChecksActualRootIsolatesProjectsAndSendsNoModelCall`；`WorkspaceRestoreFailureTest.concurrentWriteBatchExternalLockHolderAndUnavailableLockRejectWithoutWrites` | 独立 HTTP/无界面入口按实际根检查、不同项目隔离、被拒不调用模型不写会话树；独立子 JVM 持恢复锁时同项目写入拒绝、释放后恢复 |
| R14 | `WorkspaceRecoveryHardeningTest.r14UndoInterruptExternalRewriteAndCleanupFailurePreserveEvidence` | 补偿途中再次中断后重启幂等继续、第三方改写不覆盖、清理失败保留记录和备份并可重扫重试 |
| R15 | `RecoveryCommandHardeningTest.r15ExistingCommandParsingAndCompletionsUnchanged`；`WorkspaceRestoreFailureTest`、`SessionTreeAcceptanceTest`、`TreeCommandHandlerTest`、`DurableTaskManagerTest`、`WriteBatchProcessLockTest`、`WriteBatchSafetyTest` | 原 `/switch`、`/restore`、`revert_turn`、清理、任务租约/取消、工具并发与跨进程锁回归通过 |

## 5. 测试与回归对比

### 5.1 点名验收测试

命令：

```bash
mvn test "-Dtest=WorkspaceRestoreFailureTest,WorkspaceRestoreSafetyTest,SessionTreeWorkspaceIntegrationTest,SessionTreeAcceptanceTest,TreeCommandHandlerTest,CliCommandParserTest,SimpleCliCompleterTest,DurableTaskManagerTest,WriteBatchProcessLockTest,WriteBatchSafetyTest,WorkspaceRecoveryHardeningTest,RecoveryCommandHardeningTest,TaskWorkspaceAdmissionTest" "-DskipTests=false" "-Dsurefire.failIfNoSpecifiedTests=false"
```

结果（`output/workspace-recovery-hardening/after-targeted-3.log`）：

- 总计：**149 运行，0 失败，0 错误，1 跳过**（`WriteBatchSafetyTest` 原有平台跳过）。
- `WorkspaceRestoreFailureTest` 8/8、`WorkspaceRestoreSafetyTest` 7/7、`SessionTreeWorkspaceIntegrationTest` 1/1、`SessionTreeAcceptanceTest` 4/4、`TreeCommandHandlerTest` 3/3、`CliCommandParserTest` 58/58、`SimpleCliCompleterTest` 18/18、`DurableTaskManagerTest` 12/12、`WriteBatchProcessLockTest` 2/2、`WriteBatchSafetyTest` 21 运行（1 跳过）、`WorkspaceRecoveryHardeningTest` 8/8、`RecoveryCommandHardeningTest` 5/5、`TaskWorkspaceAdmissionTest` 2/2。

### 5.2 启动前基线与改造前后回归

基线记录：`output/workspace-recovery-hardening/baseline-env.log`、`baseline-quick.log`、`baseline-quick-non-tui.log`、`baseline-quick-non-tui-failed-methods.txt`、`baseline-reproduce.log`。

`mvn test -Pquick "-DskipTests=false"` 在本机 simple-tui 阶段会因 JDK 23/Mockito 与 `TerminalMarkdownRendererTest` 既有平台问题失败（基线同样失败，见 `baseline-quick.log`），因此沿用基线做法，排除 4 个已知平台类后比较 simple-coding-agent 全部测试：

```bash
mvn test -Pquick "-DskipTests=false" "-Dtest=!BottomStatusBarTest,!InlineActivityDisplayTest,!TerminalCapabilitiesTest,!TerminalMarkdownRendererTest" "-Dsurefire.failIfNoSpecifiedTests=false" -fae
```

| 项目 | 改造前（`baseline-quick-non-tui.log`） | 改造后（`after-quick-non-tui-2.log`） |
| --- | --- | --- |
| simple-coding-agent 测试总数 | 1674 | 1699 |
| Failures | 10 | 10 |
| Errors | 29 | 29 |
| Skipped | 62 | 62 |
| 失败方法集合（归一化 `(Path)` 参数后缀后） | 39 个既有失败方法 | 与基线完全一致的 39 个既有失败方法 |

失败名单与基线完全一致，均为既有环境/平台问题：评测包、Mockito/JDK 23、Windows 路径 `file://`、bubblewrap、代码索引、内存默认作用域等；**新增失败名单为空**。首次改造后运行（`after-quick-non-tui.log`）中 `MemoryCompressionBoundaryTest.memoryVariantsAppearOnceInContextAndNoCapFound` 因随机 UUID 相似度冲突偶发 64/65，单独重跑和完整重跑均通过，不计入新增失败；该测试本身具有随机性。

simple-eval 因上游 coding-agent 失败在原 quick 中未运行，单独对改造前后各执行一次 `mvn test -Pquick "-DskipTests=false" -pl simple-eval -am "-Dtest=com.simplecli.eval.**.*Test" "-Dsurefire.failIfNoSpecifiedTests=false"`：

| 项目 | 改造前（`baseline-quick-eval.log`） | 改造后（`after-quick-eval.log`） |
| --- | --- | --- |
| 测试总数 | 1237 | 1237 |
| Failures / Errors / Skipped | 133 / 600 / 75 | 133 / 600 / 75 |
| 失败或报错方法集合（按方法名去重归一化） | 300 个既有方法 | 与基线完全一致的 300 个既有方法 |

评测包的失败属于 AGENTS.md 已记录的平台/既有问题（例如 Windows 不支持 `posix:permissions`），本改造未改评测代码。

### 5.3 其他检查

- `git diff --check`：无空白错误（最终结果见交付回复/日志）。
- 所有恢复测试只在 `@TempDir` 临时项目和隔离目录执行，没有操作真实项目文件。
- 没有提交、推送或重置 Git；工作区原有分支摘要与工具并发测试改动保留。

## 6. 可复跑演示

### 演示一：中断 -> 重启 -> 查看 -> 确认撤销 -> 后台继续

对应测试：

```bash
mvn test "-Dtest=TaskWorkspaceAdmissionTest#r12WorkerDetectsNewPendingPausesClaimsAndResumesWithoutDuplicateStartup,RecoveryCommandHardeningTest#r08RestartInspectConfirmUndoRestoresBytesRemovesCreatedAndIsIdempotent,WorkspaceRecoveryHardeningTest#r14UndoInterruptExternalRewriteAndCleanupFailurePreserveEvidence" "-DskipTests=false" "-Dsurefire.failIfNoSpecifiedTests=false"
```

流程（测试内全部在临时目录复现）：

1. 准备一个预置 SQLite 队列任务的 `DurableTaskManager` 和本地假模型；启动 Worker，第一条任务完成后队列里保留待执行任务。
2. 产生中断后的待恢复记录（`testAfterFileAppliedHook` 模拟进程在写文件后退出）；此时新任务入队被拒，已排队任务不领取、模型调用数为 0。
3. 新会话读取当前项目状态；对应实际终端命令为 `/recovery` 查看、`/recovery inspect <operationId>` 只读详情、`/recovery undo <operationId>` 生成预览，输入 `yes` 后执行受限撤销，`/recovery rescan` 重新核验。
4. 撤销恢复原字节并移除本次新建文件，记录和备份清理；重复撤销无新副作用。
5. 后台 Worker 无需重启，重新开闸后剩余任务恰好执行一次；重复 rescan/open 不会新建线程池或重复执行。

### 演示二：扫描失败 -> 修复权限 -> 重扫

对应测试：

```bash
mvn test "-Dtest=WorkspaceRecoveryHardeningTest#r02ScanFailuresNeverClearProtection,TaskWorkspaceAdmissionTest#r11PreQueuedTasksWaitForScanAndRunOnceOnlyAfterClean" "-DskipTests=false" "-Dsurefire.failIfNoSpecifiedTests=false"
```

流程：

1. 扫描开始时注入目录读取 IOException（Windows 上模拟 POSIX 权限拒绝），扫描结果为 FAILED，`WorkspaceActivity` 保持阻塞，已存在的保护不会被空结果覆盖；Worker 不领取任务、不调用模型、不写文件。
2. 清除故障后执行 `/recovery rescan`（测试中调用 `scanPendingOnStartup` 并 `openAdmission`），复扫 CLEAN 后队列任务只执行一次。
3. 在真实 Linux/macOS 上可把 `.simplecli/session-tree/pending` 权限临时改为不可读触发起始 FAILED，再 `chmod 700` 恢复后执行 `/recovery rescan`；本机 Windows 无法用真实 chmod 复现该拒绝路径，故用故障注入覆盖。

## 7. 未覆盖平台与剩余限制

- **平台未实测**：只在 Windows 11 + JDK 23 实测。POSIX 权限拒绝、真实符号链接/目录联接、Linux/macOS 文件属性与不同文件系统删除语义未实测；权限失败和目录联接通过故障注入或代码路径覆盖，真实 Linux/macOS 仍需复验。
- **全局任务库边界**：默认 `~/.simplecli/tasks/tasks.db` 为多项目共用，任务行没有独立项目字段；无界面任务按实际工作目录运行，本轮没有迁移任务库或改变路由。不同项目在工作区准入上按根隔离，但共享数据库仍是全局资源。
- **进程内状态与外部进程**：`WorkspaceActivity` 只在本 JVM 共享；准入、新增任务和破坏性操作已增加磁盘只读复核，但另一个 JVM 新产生的记录仍依赖下一次准入/领取/操作检查才能被感知，不能声称跨进程实时通知或全局文件系统事务。
- **非协作外部写入**：外部编辑器、Shell 或非协作进程不遵守 `WriteCoordinator` 和恢复互斥；恢复/撤销在锁内逐路径核对，发现内容变化即拒绝覆盖，但无法阻止外部进程在检查与写入之间并发修改。跨进程锁测试验证了持有锁的独立 JVM 会阻止恢复，不代表能约束所有外部程序。
- **目录检查粒度**：后台/无界面准入对磁盘待恢复目录做保守只读枚举；只要存在条目或无法确认就拒绝，不要求后台进程解析完整会话日志；完整状态与诊断由本地 CLI 的启动扫描/`/recovery rescan` 给出。
- **既有测试失败**：`mvn test -Pquick` 的 simple-tui 平台失败（Mockito/JDK 23、`TerminalMarkdownRendererTest`）与 simple-eval 既有评测失败保持原状，未修改无关代码去绕过；基线对比见第 5 节。
- **未改动的范围**：没有调用真实模型、Docker、正式评测；没有增加模型工具、插件或大规模重构；没有提交/推送/重置；此前未提交的分支摘要改动保持原样。
