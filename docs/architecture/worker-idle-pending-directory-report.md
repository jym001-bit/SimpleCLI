# 后台 Worker 空闲忙轮询与待恢复目录检查统一｜实施与测试报告

日期：2026-12-23  
分支/基线：`layered-refactor`，开始改造时 HEAD 为 `283342bf20fc31d086acd8a23e2b5204de7950bc`（已包含上一轮尚未提交的工作区恢复加固改动）。本报告只记录本轮改动和验证；全部改动仍留在工作区，未提交、未推送。

## 1. 结论

两项问题都已先复现，再在现有源码上修复：

1. **后台 Worker 空队列忙轮询**：上一版 `workerLoop` 在没有任务时也会立刻 `continue`，导致 1 个空闲 Worker 在 5 秒内执行约 2.1 万次空领取（没有查到任务的数据库领取操作）和约 2.1 万次工作区准入检查；改造前验收测试 A01/A02 直接失败。改造后加入了有界空闲等待、条件唤醒和领取异常退避，1 个 Worker 每 5 秒约 16–17 次复查，4 个 Worker 合计约 64–68 次，不再互相唤醒。92 项点名回归中 91 项通过、1 项因本机 Windows 权限无法创建符号链接而跳过、0 失败、0 错误（统一验收矩阵中的平台跳过见第 7 节）。
2. **CLI、后台 Worker、HTTP 的待恢复目录检查不一致**：改造前后台/HTTP 的磁盘检查只直接看 `pending` 末级，而 CLI 从项目根逐级检查；同时 Windows 的目录联接（Junction，NTFS 上一种类似快捷方式的目录链接）在 JDK 23 的 `Files.isSymbolicLink` 和 `dos:reparsePoint` 上都识别不出来。用独立探针验证：把项目的 `.simplecli` 做成指向空目录的目录联接时，旧的目录判断放行了（返回 `null`，表示不拒绝）。现已新增只读共享组件 `PendingDirectoryInspector`，CLI、后台和 HTTP 改用同一套逐级、不跟随链接的磁盘判断；真实目录联接在 `.simplecli`、`.simplecli/session-tree`、`.simplecli/session-tree/pending` 三层分别拒绝，不再读取链接目标里的记录。

需要强调的实测边界：查询次数下降约 **99.9%**，但 CPU 时间下降是另一个单独测出的数字（空闲 Worker 线程 CPU 从平均约 **4912.5 ms / 5 秒** 降到约 **25.0 ms / 5 秒**）；不能把“查询少了多少”直接当成“CPU 降了多少”。跨实例（另一个 JVM 或另一个管理器实例直接写同一个 SQLite 数据库）的发现延迟从约 34 ms 升到约 180 ms，这是 300 ms 超时复查的预期取舍，仍是有界等待。

## 2. 问题根因

### 2.1 后台任务 Worker

名词说明：后台任务用 SQLite（一个本地单文件数据库）保存任务队列；每个后台 Worker 线程在循环里先拿“运行许可”（`RunPermit`，表示允许这一轮检查和执行任务，并附带工作区运行票据），再调用 `claimNext` 从数据库领取一条待执行任务。拿不到任务时称“空领取”。

旧实现的关键顺序是：

1. `acquireRunPermit(300)` 在允许运行时立即返回许可（参数 300 只用于准入被阻塞时等待）；
2. `claimNext` 在一个 SQLite 事务里查询并领取任务，空队列时返回 `null`；
3. 返回 `null` 后直接 `continue`，`finally` 归还许可和票据，马上开始下一轮。

因此没有任务时，线程仍然不停开启事务、查库、做项目根磁盘检查、归还许可；`RunPermit.close()` 里的 `notifyAll()` 也与 `this`、`admissionGate` 等多个监视器混在一起。旧版文档提到“旧版有 wait(300)”，但当前工作区版本已经没有等待。由改造前测试日志可见：

- `output/worker-idle/before-idle-acceptance.log`：保留原调度逻辑、只注入观察点的版本运行 A01/A02，5 秒内 A01 空领取 19765 次、A02 合计 20693 次，两项失败；
- `output/worker-idle/perf-idle-before.csv`：未加测试钩子的真实基准也复现同样现象（见第 8 节）。

此外，领取阶段如果数据库连续抛异常（例如 SQLite 文件暂时不可写或被锁），旧循环的外层 `catch` 吞掉异常后立即重试，没有退避。

### 2.2 待恢复目录检查

`WorkspaceRestoreService` 生成的待恢复记录固定放在项目根下的 `.simplecli/session-tree/pending/`。文件恢复过程中断时，这里会留下记录，CLI 通过启动扫描和 `/recovery` 处理；后台任务和 HTTP 无界面入口也需要在领取任务、调用模型前判断“现在能不能安全进入这个项目”。

旧实现存在三个问题：

- **判断入口不统一**：CLI 在 `WorkspaceRestoreService.listPendingFilesChecked` 里逐级检查 `.simplecli`、`.simplecli/session-tree`、`.simplecli/session-tree/pending` 并保留异常条目诊断；后台和 HTTP 的 `WorkspaceActivityAccess.diskAdmissionDeniedReason` 只直接检查 `pending` 末级。父目录是链接、父目录是普通文件、父目录属性读不到时，两边可能得出不同结论。
- **Windows 目录联接漏判**：JDK 23 在 Windows 上读取目录联接时，`BasicFileAttributes.isSymbolicLink()` 返回 `false`，而 `dos:reparsePoint` 属性读取会失败；但联接的 `BasicFileAttributes.isOther()` 为 `true`、`isDirectory()` 也为 `true`。旧的 `SnapshotPathPolicy.isSymlinkOrReparse` 只尝试 symbolic link 与 `dos:reparsePoint`，因此把联接当成普通目录。独立探针（`output/worker-idle/before-pending-dir-repro.txt`）在临时项目中创建 `.simplecli` → 空目标的目录联接后得到：`pendingExistsNoFollowViaJunction=false`、`oldIsSymlinkOrReparse(.simplecli)=false`、`oldDiskAdmissionDeniedReason=null`（旧检查放行）。
- **旧代码残留**：`WorkspaceRestoreService` 里还有 `listPendingFiles()` / `readPendingFile(Path)` 两个会吞掉读取异常的私有方法，虽然当时没有调用者，但保留下来容易被新路径误用。本轮确认仓库无真实引用后删除，并让新的共享检查统一承担可验证的读取责任。

## 3. 实际改动

### 3.1 任务 A：`DurableTaskManager` 空闲等待、条件唤醒和领取退避

文件：`simple-coding-agent/src/main/java/com/simplecli/runtime/task/DurableTaskManager.java`

- **独立的通知监视器与版本号**：新增 `notificationMonitor` 和单调递增的 `notificationVersion`。它与 SQLite 行里的执行代次（`execution`，表示同一任务第几次被领取）完全分开，只用来表示“本进程内可能出现了新工作或状态变化”。
- **Worker 循环顺序**：
  1. 尝试领取前记录 `observedVersion`；
  2. 按原逻辑调用 `acquireRunPermit(300)`；检查中、待恢复阻塞、恢复中、关闭时拿不到许可，沿用受控等待；
  3. 领取一次（`claimNext`）。空领取只标记 `idle`；成功后执行原任务流程，立即处理下一条，不在有积压时强制睡 300 ms；
  4. 无论领取成功、空领取还是领取异常，都在 `finally` 中关闭 `RunPermit` 和 `BackgroundTicket`，等待时不持有事务、工作区票据、运行许可或 `this` 锁；
  5. 若本轮为空领取，调用 `awaitIdle(observedVersion)`；`idleWaitMillis` 默认 300 ms，用 `System.nanoTime()` 算截止时间，每次被唤醒都重新检查 `running` 和版本号，只等待剩余时间，避免 `wait(0)` 无限等待。若进入等待前版本已经变化（空查询后、开始等待前入队）或管理器已关闭，则跳过等待直接重新判断。
- **唤醒来源精确化**：
  - `enqueue` 在 `INSERT` 成功提交后才推进通知版本并 `notifyAll`；
  - `openAdmission`、真正改变 `setWorkspaceRoot` 的值、`close` 也推进版本并唤醒；
  - 普通 `RunPermit.close()`（归还运行许可）不再触发空闲等待的通知，避免多个空闲 Worker 因为许可归还互相唤醒、反复查库。
- **关闭与中断**：`close()` 设置 `running=false` 并唤醒空闲等待、领取退避等待和准入等待；空闲等待或退避等待被中断时，Worker 恢复线程中断标志后按现有约定退出。任务执行期间的取消仍只影响该任务的 `RootTaskScope`，不会被当成管理器永久退出。
- **领取异常退避**：`claimNext` 抛出的 `SQLException` 或 `RuntimeException`（例如连接异常）会触发退避：100 ms → 200 ms → 400 ms → 800 ms → 1000 ms，之后维持 1 s 上限；第一次成功查询（不管有没有任务）就复位。退避等待只被 `close` 打断，忽略入队通知，避免异常期间被普通入队通知提前放出来。异常日志最多每 30 秒打印一次，只包含阶段、异常简单类名和连续失败次数，不输出异常消息、任务正文或提示词。
- **保留原有语义**：任务成功后的租约续期、取消检查、归属（`owner`）与 `lease_until` 校验、迟到结果不覆盖取消终态、`RootTaskScope.confirmStopped()` 在结果和 `cleanup_state` 提交后才发出的顺序，都未改动。原任务执行主体提取为 `runClaimedTask(Claim)`，逻辑保持原样。
- **测试观察点**：只增加包内可见的计数器和测试钩子（`claimAttemptCount`、`emptyClaimCount`、`permitGrantCount`、`permitCloseCount`、`workspaceAdmissionCheckCount`、`idleWaitEntryCount`、`idleWaitSkipCount`、`idleWaitBlockCount`、`claimFailureCount`、`claimFailureLogCount`、`setIdleWaitMillis`、空领取后等待前的测试钩子、领取异常注入器），没有增加公共控制 API，也没有在生产热路径打印每次查询。

### 3.2 任务 B：统一的待恢复目录只读检查

- **新增** `simple-coding-agent/src/main/java/com/simplecli/snapshot/PendingDirectoryInspector.java`
  - 只能由规范化项目根构造，固定检查 `<项目根>/.simplecli`、`.simplecli/session-tree`、`.simplecli/session-tree/pending` 三层；不接受命令行传入任意目录；
  - 逐级用 `NOFOLLOW_LINKS`（读取属性时不跟随链接）读取 `BasicFileAttributes`；任一级明确抛 `NoSuchFileException` 就判为 `NOT_CREATED`（受控目录尚未建立，磁盘层可放行）；链接、Windows 目录联接、非目录、属性读不到都判为 `UNVERIFIABLE` 并指出具体层级，不继续访问问题祖先下面的子路径；
  - 枚举整个目录而不是只匹配 `*.json`（避免漏掉异常条目）；已确认的普通 `.json` 文件放入 `recordFiles`；链接、不是普通文件、读不到属性、非 JSON/临时残留分别记为异常条目并生成诊断；
  - 目录打开失败、迭代中途失败（`DirectoryIteratorException`）、关闭阶段异常、权限异常、运行时异常都返回 `UNVERIFIABLE`，不会因为“先读到部分健康记录”或“抛出异常被吞掉”就当成空目录放行；
  - 结果 `Inspection` 是不可变对象，包含目录状态（`NOT_CREATED / EMPTY / ENTRIES_PRESENT / UNVERIFIABLE`）、是否完整枚举、记录文件、异常条目、诊断；`diskAllowed()` 只有 `NOT_CREATED` 和 `EMPTY` 为真；
  - 不创建目录、不删除记录、不解析 JSON、不启动快照、不解除进程内阻塞；诊断把项目根绝对路径替换成 `<项目根>`，不输出文件正文、历史消息或敏感绝对路径；
  - 复用现有公开测试钩子 `WorkspaceRestoreService.testPendingListingFailureHook`、`testPendingEnumerationEntryHook`，并增加包内可注入的 `FileAccess` 适配器（属性读取、链接判断、打开目录）用于确定性故障测试；`WorkspaceRestoreService.resetTestHooks()` 会一并重置，避免污染其他用例。
- **修改** `simple-coding-agent/src/main/java/com/simplecli/snapshot/SnapshotPathPolicy.java`
  - `isSymlinkOrReparse` 增加标准属性判断：`BasicFileAttributes.isSymbolicLink() || isOther()` 都视为不安全；读取失败按不安全处理（返回 `true`）。这样 Windows 目录联接不再漏判，并保留原有 `dos:reparsePoint` 兼容检查。
- **修改** `simple-coding-agent/src/main/java/com/simplecli/snapshot/WorkspaceRestoreService.java`
  - `listPendingFilesChecked()` 改为委托 `PendingDirectoryInspector`，`UNVERIFIABLE` 转成 `IOException` 继续走原失败路径，异常条目转成既有 `PendingDirProblem`，后续 JSON 版本、操作 ID、来源日志、备份、检查点、撤销资格等完整解析逻辑全部保留；
  - 删除无真实引用的吞错私有方法 `listPendingFiles()` 和 `readPendingFile(Path)`；
  - `resetTestHooks()` 同步重置新组件的测试适配器。
- **修改** `simple-coding-agent/src/main/java/com/simplecli/snapshot/WorkspaceActivityAccess.java`
  - `diskAdmissionDeniedReason(Path)` 改为调用 `PendingDirectoryInspector`：`UNVERIFIABLE` 返回原“无法确认项目待恢复目录状态”的错误文案；存在记录或异常条目时返回原“当前项目存在未完成的文件恢复记录（列出条目名）……”的拒绝文案；无条目返回 `null`。
  - 后台 Worker 的准入检查和 HTTP 无界面入口原有调用链不变（HTTP 经 `WorkspaceRecoveryGate` → `WorkspaceActivityAccess`），因此 CLI、后台、HTTP 现在共享同一磁盘判断，同时各自保留进程内阻塞状态（CLI 独占期间扫描、后台已登记的检查中状态等）。
- **修改** `simple-coding-agent/src/main/java/com/simplecli/cli/WorkspaceRecoveryGate.java`：只补充注释，说明目录检查已统一到共享组件。

### 3.3 新增测试与基准（不进入默认 Surefire）

- `simple-coding-agent/src/test/java/com/simplecli/runtime/task/DurableTaskIdleTest.java`：A01–A08 共 9 个测试方法（A07 含退避、限频日志、关闭打断两个方法）。
- `simple-coding-agent/src/test/java/com/simplecli/snapshot/PendingDirectoryInspectorTest.java`：B01–B06 共 8 个测试方法；其中一个真实符号链接用例在本机因权限跳过，另有确定性注入 `BasicFileAttributes.isSymbolicLink=true` 的测试覆盖同一分支。
- `simple-coding-agent/src/test/java/com/simplecli/cli/PendingDirectoryEntryTest.java`：CLI、后台、HTTP 三入口一致性和运行时状态变化共 6 个测试方法。
- `simple-coding-agent/src/test/java/com/simplecli/runtime/task/DurableTaskIdleBenchmark.java`：独立 `main` 性能实验程序（类名不匹配 Surefire 的 `*Test`，不会在常规测试中运行），前后各执行一次。
- 新测试全部使用临时目录、临时项目、独立 SQLite 数据库、假模型和假任务执行器，不调用真实模型或 Docker。

## 4. 两张关键时序图

### 4.1 后台 Worker 领取与空闲等待

```mermaid
sequenceDiagram
    participant W as Worker 线程
    participant N as 通知监视器 notificationMonitor
    participant P as 运行许可 RunPermit
    participant DB as SQLite 任务库

    loop running 为 true
        W->>N: 读取 observedVersion
        W->>P: acquireRunPermit(300)
        alt 检查中/阻塞/恢复中/关闭
            P-->>W: null
            Note over W: 回到循环开头，不查库
        else 允许运行
            P-->>W: 获得许可（登记运行票据）
            W->>DB: claimNext(scope)
            alt 领取到任务
                DB-->>W: Claim(归属 owner、租约 lease_until、execution)
                W->>W: runClaimedTask：执行、续租、取消检查、回写结果
                W->>W: finally 中归还许可和票据
                Note over W: 立即回到循环开头处理下一条，不额外睡 300ms
            else 空领取
                DB-->>W: null
                W->>W: finally 中归还许可和票据
                W->>N: awaitIdle(observedVersion)
                alt 版本已变化或已关闭
                    N-->>W: 跳过等待，立刻重查
                else 版本未变
                    N-->>W: 等待至最多 300ms，或被通知/关闭唤醒
                    Note over W,N: 每次唤醒按 running 与版本重查；本地入队/开放/根变化/关闭会推进版本并 notifyAll
                end
            else 领取异常 SQLException/RuntimeException
                DB-->>W: 异常
                W->>W: finally 归还许可和票据；退避 100→200→400→800→1000ms
                W->>N: awaitClaimFailureBackoff（只被 close 打断，忽略入队通知）
                Note over W: 首次成功查询后复位；异常日志最多每 30s 一次，只记阶段+异常类名+次数
            end
        end
    end
```

说明：入队时 `enqueue` 必须在数据库插入成功后调 `signalTaskNotification()`（推进版本并唤醒）；归还 `RunPermit` 不触发通知，所以 4 个空闲 Worker 不会互相唤醒。等待期间不持有 `this`、SQLite 事务、文件锁或 `RunPermit`。

### 4.2 待恢复目录共享检查

```mermaid
sequenceDiagram
    participant C as 调用方：CLI / 后台 Worker / HTTP
    participant I as PendingDirectoryInspector
    participant FS as 文件系统（真实或测试 FileAccess）

    C->>I: new PendingDirectoryInspector(projectRoot).inspect()
    I->>I: 规范化 projectRoot，固定拼接 .simplecli/session-tree/pending
    Note over I: 只读：不创建目录、不删除记录、不解析 JSON

    loop 逐级检查 .simplecli → .simplecli/session-tree → .simplecli/session-tree/pending
        I->>FS: NOFOLLOW_LINKS 读取 BasicFileAttributes
        alt 明确 NoSuchFileException
            FS-->>I: 该级不存在
            I-->>C: NOT_CREATED（磁盘层可放行；不覆盖进程内阻塞）
        else 属性读取失败
            FS-->>I: IOException / RuntimeException
            I-->>C: UNVERIFIABLE（指出具体层级，保守拒绝）
        else 是符号链接、Windows 目录联接或其他非常规属性
            FS-->>I: isSymbolicLink/isOther/isSymlinkOrReparse 为真
            I-->>C: UNVERIFIABLE（指出具体层级，不访问目标）
        else 不是目录
            FS-->>I: isDirectory=false
            I-->>C: UNVERIFIABLE（指出具体层级）
        end
    end

    I->>FS: 打开 pending 目录（DirectoryStream）
    alt 打开失败
        FS-->>I: IOException / RuntimeException
        I-->>C: UNVERIFIABLE（打开待恢复记录目录失败）
    else 打开成功
        loop 枚举每一个条目（不只匹配 *.json）
            I->>FS: 逐个 NOFOLLOW_LINKS 读属性并分类
            alt 普通 .json 文件
                I->>I: 加入 recordFiles
            else 链接/非普通文件/读不到/非 JSON 或 .tmp 残留
                I->>I: 加入 abnormalEntries（保留原样，生成诊断）
            end
        end
        alt 迭代或关闭抛异常
            I-->>C: UNVERIFIABLE（部分结果不解除保护）
        else 完整枚举
            alt 没有任何条目
                I-->>C: EMPTY（磁盘层可放行）
            else 有条目
                I-->>C: ENTRIES_PRESENT
                Note over C: 后台/HTTP 拒绝并列出条目名；CLI 继续完整解析 JSON 并判断 CLEAN/PENDING/FAILED
            end
        end
    end
```

说明：后台/HTTP 只根据检查结果决定能否进入，不做 JSON 业务解析；CLI 仍由 `WorkspaceRestoreService` 完整扫描，负责版本、操作 ID、来源日志、备份、检查点、幂等收尾和撤销资格。两边共享的是同一磁盘状态下的安全判断，CLI 处理完记录后各入口会重新读磁盘。

## 5. 验收矩阵证据（A01–B07）

所有证据日志在 `output/worker-idle/` 下；点名回归最终结果见 `after-targeted.log`（92 项，0 失败、0 错误、1 跳过，BUILD SUCCESS）。

| 编号 | 覆盖测试方法 | 结果与证据 |
| --- | --- | --- |
| A01 | `DurableTaskIdleTest.a01SingleIdleWorkerDoesNotBusyPoll` | 改造前版失败（5 秒空领取 19765 次，`before-idle-acceptance.log`）；改造后通过：预热 1 秒后观察 5 秒，空领取 ≤25、领取尝试 ≤25、目录检查 ≤25、至少复查 1 次，许可发放数等于归还数 |
| A02 | `DurableTaskIdleTest.a02FourIdleWorkersDoNotWakeEachOtherAndStayWithinBudget` | 改造前失败（4 个 Worker 合计 20693 次空领取）；改造后通过：5 秒合计空领取/尝试/检查均 ≤100，没有互相唤醒 |
| A03 | `DurableTaskIdleTest.a03EnqueueBetweenEmptyClaimAndWaitIsNotLost` | 用同步钩子让 Worker 停在“空领取后、进入等待前”，此时入队再放行；空闲等待设为 10 秒，任务在 2 秒内被唤醒并只执行一次，`idleWaitSkipCount` 增加 |
| A04 | `DurableTaskIdleTest.a04WaitingWakeAndBacklogDoNotSleepPerTask` | 进入 10 秒等待后本地入队，2 秒内唤醒；随后连续排队 7 条任务（含首条领走后释放积压），全部在 3 秒内完成、共执行 8 次且结果完整，没有每条任务都睡 300 ms |
| A05 | `DurableTaskIdleTest.a05SecondInstanceEnqueueIsDiscoveredWithinBoundedTimeout` | 第二个未启动的管理器实例向同一个临时 SQLite 库入队（不会发出第一个实例的本地通知），第一个管理器在 4 秒内有界超时发现并只执行一次 |
| A06 | `DurableTaskIdleTest.a06BlockedAdmissionDoesNotClaimAndReopenRunsOnce` | 空闲时运行许可归还为 0；`blockAdmission` 期间领取/许可数为 0，另一写入者入队；`openAdmission` 后只执行一次，最终许可归还 |
| A07 | `DurableTaskIdleTest.a07ClaimFailureBackoffRateLimitedLoggingAndRecovery`、`a07CloseInterruptsIdleWaitAndClaimFailureBackoffWait` | 注入至少 3 次 SQL 领取异常：重试间隔分别不小于 70 ms、150 ms（退避生效且频率有上限），日志只出现 1 次且含“领取任务异常（SQLException）”和失败次数，不泄露任务正文；恢复后任务执行一次。空闲等待和退避等待都能在 1 秒内被 `close` 打断，无存活 Worker 线程、无票据泄漏 |
| A08 | `DurableTaskIdleTest.a08ExpiredLeaseIsRecoveredOnceAndCloseLeavesNoTicket` + 原有 `DurableTaskManagerTest`（12 项） | 数据库里别的 owner 留下的过期租约任务被回收一次；阻塞期取消、终态不可再取消、关闭后无运行票据；原有租约、归属、取消、迟到结果测试全部通过 |
| B01 | `PendingDirectoryInspectorTest.b01MissingAndEmptyDirectoriesAreConsistentAndCreateNothing`、`PendingDirectoryEntryTest.b01MissingAndEmptyDirectoriesAgreeAcrossCliBackgroundAndHttp` | 目录各级缺失和空目录：检查不创建 `.simplecli` 或 pending；CLI 为 CLEAN，后台磁盘判断/准入 Gate 不拒绝，后台任务可执行一次，HTTP 假模型调用一次且放行 |
| B02 | `PendingDirectoryInspectorTest.b02RegularFileAtEachLevelRejectedWithLevelName`、`PendingDirectoryEntryTest.b02RegularFileAtEachLevelRejectedByCliBackgroundAndHttp` | 三层分别替换成普通文件：检查指出具体层级并判为无法确认；CLI FAILED，后台/HTTP 拒绝（HTTP 假模型调用为 0，后台任务入库但未领取执行），文件内容保持原样 |
| B03 | `PendingDirectoryInspectorTest.b03RealDirectoryLinksAtEachLevelRejectedWithoutReadingTarget`、`b03InjectedSymbolicLinkAttributeAtEachLevelRejected`、`b03SymlinkToMissingTargetRejectedWhenPlatformSupports`（跳过）、`PendingDirectoryEntryTest.b03DirectoryLinkRejectedByHttpAndBackgroundWithoutReadingTargetRecords` | 真实 Windows 目录联接在 `.simplecli`、`session-tree`、`pending` 三层分别指向空目录和非空目录：全部拒绝；不读取目标里的 `leaked.json`，拒绝信息不含目标记录内容，目标文件字节不变；真实符号链接到不存在目标的用例因本机无法创建符号链接而跳过，同分支由注入 `isSymbolicLink=true` 的确定性测试覆盖并通过 |
| B04 | `PendingDirectoryInspectorTest.b04HealthyCorruptAbnormalAndResidualEntriesDiagnosedWithoutDeletion`、`PendingDirectoryEntryTest.b04PendingEntriesRejectedByHttpAndBackgroundWithoutDeletion` | 合法损坏 JSON、目录形式的 `.json`、孤立 `.tmp`、注入链接条目、注入不可读条目、真实中断产生的待恢复记录：全部保守拒绝且原样保留，不删除任何文件，备份仍在，健康记录可定位；后台/HTTP 拒绝，目标文件不变 |
| B05 | `PendingDirectoryInspectorTest.b05AttributeOpenEnumerationAndCloseFailuresAreUnverifiableAndKeepBlocking`、`PendingDirectoryEntryTest.b05ListingAndEnumerationFailuresRejectedByHttpAndBackground` | 逐级属性读取失败、打开目录失败、枚举中途失败、关闭目录失败、列表钩子失败都判为 `UNVERIFIABLE`，不会被当成空目录；已有进程内阻塞不被清除，重新扫描仍受保护；HTTP 拒绝、后台不领取；旧测试钩子确实命中新路径 |
| B06 | `PendingDirectoryInspectorTest.b06RuntimeNewRecordRescanAndTwoProjectRootsIsolated`、`PendingDirectoryEntryTest.b06RuntimeRecordPausesOnlyItsOwnRootForBackgroundAndHttp` | 两个独立项目根和独立数据库互不影响：运行时新增待恢复记录后只暂停对应项目，另一个项目照常完成；HTTP 只拒绝第一个根；处理后重新检查恢复 CLEAN，后台任务只执行一次 |
| B07 | 既有回归：`DurableTaskManagerTest`(12)、`TaskWorkspaceAdmissionTest`(2)、`HeadlessTaskOutcomeTest`(22)、`HeadlessRequestBudgetTest`(4)、`RecoveryCommandHardeningTest`(5)、`WorkspaceRecoveryHardeningTest`(8)、`WorkspaceRestoreFailureTest`(8)、`WorkspaceRestoreSafetyTest`(7)、`SessionTreeWorkspaceIntegrationTest`(1) | 全部通过。旧恢复命令、本地 `yes` 批准、故障补偿、工作区准入、HTTP 无界面入口与租约/取消测试均无回归；未向 HTTP、模型或微信开放撤销能力 |

## 6. 测试执行与前后失败名单

### 6.1 点名回归（改造后）

命令：

```bash
mvn test "-Dtest=DurableTaskManagerTest,TaskWorkspaceAdmissionTest,HeadlessTaskOutcomeTest,HeadlessRequestBudgetTest,RecoveryCommandHardeningTest,WorkspaceRecoveryHardeningTest,WorkspaceRestoreFailureTest,WorkspaceRestoreSafetyTest,SessionTreeWorkspaceIntegrationTest,DurableTaskIdleTest,PendingDirectoryInspectorTest,PendingDirectoryEntryTest" "-DskipTests=false" "-Dsurefire.failIfNoSpecifiedTests=false"
```

结果（`output/worker-idle/after-targeted.log`）：**92 项，0 失败、0 错误、1 跳过，BUILD SUCCESS**。改造前基线同类回归（不含本轮新增测试类）见 `output/worker-idle/before-targeted.log`：69 项，0 失败、0 错误、0 跳过。

各新测试类：

- `DurableTaskIdleTest`：9 项全部通过；
- `PendingDirectoryInspectorTest`：8 项，7 通过、1 跳过；
- `PendingDirectoryEntryTest`：6 项全部通过。

### 6.2 快速回归 `mvn test -Pquick "-DskipTests=false"`

1. 直接执行规定命令：在 `simple-tui` 模块被本机既有的 JDK 23 / Mockito 与 `TerminalMarkdownRendererTest.wrapsWideMultiColumnTableInsideTerminalWidth` 问题中断，测试未进入 `simple-coding-agent`。这与基线及上一轮加固报告一致，属于既有平台问题，日志：`output/worker-idle/after-quick.log`。
2. 按上一轮加固报告相同做法，排除 4 个已知平台失败 TUI 测试类后重跑：

```bash
mvn test -Pquick "-DskipTests=false" "-Dtest=!BottomStatusBarTest,!InlineActivityDisplayTest,!TerminalCapabilitiesTest,!TerminalMarkdownRendererTest" "-Dsurefire.failIfNoSpecifiedTests=false" -fae
```

结果（`output/worker-idle/after-quick-non-tui.log`）：

| 项目 | 上一轮加固基线（`output/workspace-recovery-hardening/after-quick-non-tui-2.log`） | 本轮改造后（`output/worker-idle/after-quick-non-tui.log`） |
| --- | --- | --- |
| simple-coding-agent 测试数 | 1699 | 1722（新增 23 项本任务测试） |
| 失败 / 错误 / 跳过 | 10 / 29 / 62 | 11 / 29 / 63 |

- 失败/错误方法名单归一化对比后：**新增 1 个失败**：`MemoryCompressionBoundaryTest.memoryVariantsAppearOnceInContextAndNoCapFound`。这是该测试本身已有的随机性问题（上一轮加固报告第 6 节已经记录过同一测试偶发 64/65），不是本轮改动引起：测试连续写入 64 条 `FACT-CAP<i>-<随机UUID>` 记录并期望 65 条，但冲突检测器会把数字掩码后字母序列相同的两条记录判为“仅有数字不同”的冲突。独立探针（`output/worker-idle/probe/MemoryProbe2.java`）连续跑 20 轮，有 5 轮出现同类冲突（如 `FACT-CAP45-1394d8522f12` 与 `FACT-CAP9-79d305660f90` 掩码后相同），确认是既有测试的随机失败；该测试不涉及本轮修改的后台等待或待恢复目录代码。
- 跳过数 +1 即 `PendingDirectoryInspectorTest.b03SymlinkToMissingTargetRejectedWhenPlatformSupports` 的本机符号链接权限跳过。
- 其余 33 个失败方法（对比上一轮基线无删除）均为既有环境/平台问题：评测包、Mockito/JDK 23、Windows 路径、bubblewrap、代码索引、内存默认作用域等，没有新增其他失败。
- `simple-eval` 在上游 `simple-coding-agent` 失败时会被 Maven Reactor 跳过，因此按上一轮相同命令单独补跑：

```bash
mvn test -Pquick "-DskipTests=false" -pl simple-eval -am "-Dtest=com.simplecli.eval.**.*Test" "-Dsurefire.failIfNoSpecifiedTests=false"
```

结果：全量重跑（`output/worker-idle/after-quick-eval-2.log`）为 **1237 项，133 失败、600 错误、75 跳过**，与基线 `output/workspace-recovery-hardening/baseline-quick-eval.log` 完全一致。第一次运行（`after-quick-eval.log`）多出 1 个错误 `EvalRunnerProgressTest.preservesCompletedRunWhenRunnerIsKilledWithAnotherAttemptInFlight`（读取被杀死子进程输出时 `MalformedInputException`，属于该用例的进程时序偶发）；单独用 `-pl simple-eval -am -Dtest=EvalRunnerProgressTest` 重跑 3 项全通过，完整重跑也恢复为基线数字。本轮未改评测模块，该错误不计入新增失败。

## 7. 已知平台跳过

- `PendingDirectoryInspectorTest.b03SymlinkToMissingTargetRejectedWhenPlatformSupports`：本机为 Windows 11，创建符号链接需要管理员权限或开发者模式，`Files.createSymbolicLink` 抛 `FileSystemException`（“客户端没有所需的特权”），JUnit 按 assumption 跳过，日志 `after-targeted.log` 与 Surefire XML 中有明确原因。
- 替代覆盖：同一 B03 分支另有 `b03InjectedSymbolicLinkAttributeAtEachLevelRejected`，通过包内 `FileAccess` 适配器在三个层级分别返回 `BasicFileAttributes.isSymbolicLink() == true`，确定性验证拒绝路径且不读取目标；**该测试属于注入文件属性测试，不把它写成真实操作系统符号链接测试通过**。
- Windows 目录联接（Junction）是真实操作系统对象，已在本机实测通过（`b03RealDirectoryLinksAtEachLevelRejectedWithoutReadingTarget`）。
- 其他平台（Linux/macOS 的真实符号链接、权限拒绝等）未在本机执行，不能声称所有平台通过。

## 8. 性能实测（改造前后）

### 8.1 实验条件

- 独立程序 `DurableTaskIdleBenchmark`，同一台机器（Windows 11 10.0，JDK 23.0.2，24 逻辑 CPU）、同一套线程数和空 SQLite 临时数据库、干净临时项目根；与稳定性单测分开运行，不写入 CI。
- 每组先预热 5 秒，再采集 5 个连续 5 秒窗口（`output/worker-idle/perf-idle-before.csv`、`perf-idle-after.csv`）。
- 记录每窗口：`claimAttempts`（领取尝试）、`emptyClaims`（空领取）、`admissionChecks`（工作区准入/目录检查）、`permitGrants/permitCloses`、Worker 线程 CPU 时间（`ThreadMXBean`，按线程名 `simplecli-task-worker*` 汇总）与进程 CPU 时间（`OperatingSystemMXBean`）。
- wait latency 单独采样：每个样本重新入队一条无副作用任务，从入队到开始执行计时；本地唤醒 30 个样本，跨实例（用未启动的第二个管理器实例直接写同一 SQLite，不经过本地通知）15 个样本；样本之间等待 120 ms 让管理器回到空闲，统计中位数和 P95（95% 样本不超过该值，最近秩法）。
- 改造前日志：`output/worker-idle/perf-before.log`；改造后日志：`output/worker-idle/perf-after.log`；汇总：`perf-summary-before.txt`、`perf-summary-after.txt`、`perf-latency-summary-before.csv`、`perf-latency-summary-after.csv`。

### 8.2 空闲查询与 CPU（5 个 5 秒窗口的平均值）

| Worker 数 | 指标（每 5 秒窗口） | 改造前 | 改造后 | 变化 |
| --- | --- | ---: | ---: | ---: |
| 1 | 空领取次数 | 21193.80 | 16.60 | 约 -99.92% |
| 1 | 目录/准入检查次数 | 21193.80 | 16.60 | 约 -99.92% |
| 1 | 领取尝试次数 | 21193.80 | 16.60 | 约 -99.92% |
| 1 | Worker 线程 CPU 时间（ms） | 4912.50 | 25.00 | 约 -99.49% |
| 1 | 进程 CPU 时间（ms） | 4928.13 | 34.38 | 约 -99.30% |
| 4 | 空领取次数（合计） | 22558.00 | 66.40 | 约 -99.71% |
| 4 | 目录/准入检查次数（合计） | 22558.20 | 66.40 | 约 -99.71% |
| 4 | 领取尝试次数（合计） | 22557.80 | 66.40 | 约 -99.71% |
| 4 | Worker 线程 CPU 时间（ms，合计） | 6200.00 | 43.75 | 约 -99.29% |
| 4 | 进程 CPU 时间（ms） | 6206.25 | 59.38 | 约 -99.04% |

窗口范围：改造前 1 个 Worker 空领取 19508–21682 次/5 秒、4 个 Worker 合计 21899–23195 次/5 秒；改造后 1 个 Worker 16–17 次/5 秒、4 个 Worker 合计 64–68 次/5 秒（4 个 Worker × 约 16.6 次 / 5 秒，符合 300 ms 有界复查）。

解读注意：

- 上述 CPU 时间是本机 `ThreadMXBean` / 进程 CPU 时间的实测采样，不是用查询降幅推算的。查询次数降幅与 CPU 降幅数值接近只是这次实测的结果，不同机器、JDK、数据库状态可能不同，报告不把两者等同。
- 改造前基准中许可发放与归还计数在窗口采样点可能相差 1（Worker 正好在领取循环中间），不是票据泄漏；改造后空闲时许可全部归还且计数相等。
- 5 个窗口的 CPU 采样精度有限（Windows 上常以 15.625 ms 为粒度），所以改造后单窗口会出现 15.625 ms 与 46.875 ms 等跳动，看平均值和量级即可。

### 8.3 入队到开始执行的延迟（独立采样）

| Worker 数 | 方式 | 样本数 | 改造前中位数 / P95（ms） | 改造后中位数 / P95（ms） |
| --- | --- | ---: | ---: | ---: |
| 1 | 本地唤醒（同一管理器实例） | 30 | 6.5235 / 8.4299 | 6.8645 / 12.2960 |
| 1 | 跨实例定时发现（第二个实例写同一库） | 15 | 34.1139 / 36.4095 | 181.2582 / 185.5808 |
| 4 | 本地唤醒（同一管理器实例） | 30 | 6.8562 / 11.2575 | 8.3970 / 10.3966 |
| 4 | 跨实例定时发现（第二个实例写同一库） | 15 | 33.8860 / 35.4814 | 179.1519 / 183.9093 |

- 本地唤醒在改造后仍然很快（中位数约 7–8 ms，P95 约 10–12 ms），说明条件版本来回检查没有丢失本地入队通知；与改造前的毫秒级差异属于小样本和线程调度波动，量级未变。
- 跨实例延迟变大是预期取舍：改造前靠毫秒级空轮询“顺便”发现其他进程写入，改造后最多等 300 ms 超时复查；实测中位数约 180 ms，P95 约 186 ms，没有超过 300 ms 上界（样本之间 120 ms 安静等待使空闲等待往往剩约 180 ms）。如果将来对跨实例发现延迟有更严格要求，可调小空闲等待，但会增加空查询次数，需要在查询/CPU 和发现延迟之间权衡，本轮保持任务书要求的约 300 ms。

## 9. 原始数据位置

- 环境与基线：`output/worker-idle/baseline-env.txt`、`output/worker-idle/before-targeted.log`、`output/worker-idle/before-idle-acceptance.log`
- 改造前待恢复目录探针：`output/worker-idle/before-pending-dir-repro.txt`（源码 `output/worker-idle/baseline-repro/OldPendingCheckProbe.java`）
- 性能原始数据：`output/worker-idle/perf-before.log`、`perf-after.log`、`perf-idle-before.csv`、`perf-idle-after.csv`、`perf-latency-raw-before.csv`、`perf-latency-raw-after.csv`、`perf-latency-summary-before.csv`、`perf-latency-summary-after.csv`、`perf-summary-before.txt`、`perf-summary-after.txt`
- 点名回归与新增测试日志：`output/worker-idle/after-targeted.log`、`after-idle-core.log`、`after-idle-all.log`、`b-snapshot-1.log`、`b-snapshot-2.log`、`b-cli-1.log`、`mid-targeted.log`
- 快速回归日志：`output/worker-idle/after-quick.log`、`after-quick-non-tui.log`、`after-quick-eval.log`
- 上一轮基线对照：`output/workspace-recovery-hardening/after-quick-non-tui-2.log`、`baseline-quick-eval.log`、`after-quick-eval.log`
- 随机失败排查探针：`output/worker-idle/probe/MemoryProbe.java`、`MemoryProbe2.java`；`MemoryCompressionBoundaryTest` 整类重跑通过日志：`output/worker-idle/memory-flake-rerun-pass.log`

## 10. 剩余边界与已知限制

1. **只读检查不能消除检查后的竞争**：`PendingDirectoryInspector` 只做文件系统读取；检查通过后、任务真正运行前，外部程序或其他进程仍可能在磁盘上新增/替换待恢复目录或链接。这属于“检查后、使用前”的固有时间窗（TOCTOU）；本轮保持任务轻量，没有把整个任务执行期间都锁住 `.simplecli`，也没有假装没有这个窗口。CLI 在独占文件锁内复核记录和路径指纹的撤销/补偿逻辑保持不变。
2. **后台/HTTP 只做目录层安全判断**：合法但内容待处理的 JSON 记录对后台/HTTP 来说统一保守拒绝（不看内容）；CLI 仍执行完整业务解析。异常条目、非 JSON 与 `.tmp` 残留一律保留原样，不自动删除。
3. **跨实例发现延迟**：本地入队实时唤醒；其他 JVM/管理器实例直接写库或磁盘状态变化最多约 300 ms 后发现。这是为了换取空队列低查询/低 CPU 的明确取舍，见 8.3。
4. **Windows 目录联接检测**：已用真实 Junction 验证，依赖 `BasicFileAttributes.isOther()` 识别；Linux/macOS 符号链接和其他文件系统语义未在本机实测。创建符号链接的测试因本机权限跳过，对应分支由注入文件属性测试确定性覆盖。
5. **CPU 数据**：性能实验只在当前 Windows/JDK 23 环境测量，受系统负载和计时粒度影响；没有把绝对 CPU 断言加入 CI，常规测试只做有界次数与行为断言。
6. **未做无关重构**：没有修改工具并发策略、任务库结构、租约 SQL 语义、`/recovery` 命令协议、会话树/快照格式或评测模块；未调用真实模型、Docker 或正式评测；未提交或推送 Git。

## 11. 文档同步

- `AGENTS.md`：补充后台 Worker 空队列有界等待、条件唤醒、领取异常退避和待恢复目录统一逐级检查（含 Windows 目录联接）的行为规则。
- `README.md`：补充后台任务空闲等待与待恢复目录统一检查的用户可理解说明。
- `docs/agents-reference.md`：记录 `PendingDirectoryInspector` 的职责、`DurableTaskManager` 通知版本/退避参数和检查结果分类。
- `docs/phase-24-session-tree-workspace-restore.md`：同步后台 Worker 空闲等待与三层统一检查、Windows 目录联接识别的实现说明。
