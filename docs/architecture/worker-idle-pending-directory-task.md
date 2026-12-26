# SimpleCLI 后台空闲等待与待恢复目录检查统一｜执行任务书

## 交给执行 Agent

请在 D:\pailcli\simplecli-main 实施这两项修复，完成代码、离线测试、前后对照和交付报告。先读 AGENTS.md、相关子目录规则及 docs/architecture/workspace-recovery-hardening-report.md。本文中的改造方案和验收数字是要求，不能当成已完成结果。

**基线特别提醒**：编写本文时 HEAD 为 283342b，上一轮恢复加固还在工作区，DurableTaskManager 和 WorkspaceRestoreService 已修改，WorkspaceActivityAccess 等文件尚未跟踪。必须基于当前磁盘源码继续，先记录 git status、提交号、相关文件清单和初始测试结果。仅使用 HEAD 会漏掉本轮要修的问题。保留已有修改和新增文件，不重置、不切分支、不自行推送。若最新版本已修复某项，先用测试证明，再仅补缺口。

只改后台等待、待恢复目录只读检查及相关测试文档。保留现有 /recovery、后台任务租约、树形会话、快照、运行许可和锁协议。不要顺带重构整个恢复服务、迁移任务库或修改工具并发策略。所有实验使用隔离临时用户目录、临时项目、独立 SQLite 库及假模型。不得在真实项目执行恢复、清理、建链接或修改权限，不调用真实模型、Docker、正式评测。

## 1. 现状与目标

下列路径相对 simple-coding-agent/src/main/java/com/simplecli/，行号按当前未提交版本。先核对方法名及调用者。

| 入口 | 当前行为 | 本轮目标 |
| --- | --- | --- |
| runtime/task/DurableTaskManager.java 的 workerLoop，约 381 行 | acquireRunPermit(300) 在可运行时立即返回。claimNext 返回 null 后 continue，finally 归还许可，马上开始下一轮。旧版有 wait(300) | 空队列时先归还许可，再有界等待；本地入队快速唤醒，其他进程写入也能在超时复查时发现 |
| 同文件 acquireRunPermit、RunPermit.close、enqueue、openAdmission、close | this 和 admissionGate 两个监视器并存，归还许可也会 notifyAll。claimNext 持有同步锁并运行 SQLite 事务 | 不持锁、不占票据等任务；避免通知遗漏、多线程相互唤醒及反向锁序 |
| 同文件 workerLoop 外层 catch | 捕获异常后直接继续，持续数据库异常可能导致快速重试 | 领取异常有限频率退避且可关闭，不重新执行已产生副作用的任务 |
| snapshot/WorkspaceRestoreService.java 的 listPendingFilesChecked，约 2366 行 | 检查 .simplecli、session-tree、pending 各级属性，枚举 *.json，保留故障注入和异常条目诊断 | 提取可复用的目录检查，保留完整业务解析及按操作 ID 的诊断 |
| snapshot/WorkspaceActivityAccess.java 的 diskAdmissionDeniedReason，约 83 行 | 只直接检查 pending 末级，枚举所有条目。父目录链接指向空目录时可能与 CLI 判断不同 | 后台与 HTTP 使用相同的逐级检查和磁盘判定 |
| cli/WorkspaceRecoveryGate.java、HeadlessTaskEntry.java | HTTP 与后台使用实际项目根执行无界面任务。独立 HTTP 进程不依赖 CLI 启动扫描 | 保留无界面入口的独立检查，禁止把另一个项目的检查结果用于当前项目 |

代码已能说明空队列循环缺少等待，CPU、查询量和响应延迟收益需测量。路径差异需在可建链接的平台验证，不能把未执行的场景描述成已发生的数据事故。

## 2. 任务 A：修复空队列忙轮询

### A1. 先写能暴露问题的测试

在现有 DurableTaskManagerTest 或独立 DurableTaskIdleTest 中，使用包内测试观察点统计实际 claimNext 次数、空领取次数、许可发放/归还次数。不得为了测试暴露公共控制 API 或在生产热路径打印每次查询。用真实临时 SQLite 和无副作用 TaskRunner。先在保留原调度逻辑的版本跑出空闲基线，记录注入观察点的方式。

### A2. 重排 Worker 的一次循环

建议采用以下顺序，允许等价实现。

1. 在尝试领取**之前**记录当前任务通知版本号。使用单调递增的 long 或等价信号，不能和 SQLite 行中的 execution 代次混用。
2. 按原逻辑取得 RunPermit。检查中、阻塞、恢复中、关闭时不领取任务。许可为空时沿用受控等待，确保没有无间隔异常路径。
3. 领取一次。成功后保持原执行、续租、取消、最终结果回写与 scope.confirmStopped 顺序。处理完任务立即尝试下一条，不在有积压时强加 300 ms 延迟。
4. 空领取只标记本轮空闲，退出领取区域，在 finally 中归还许可和 BackgroundTicket。注意循环体内 continue 会跳过 finally 之后的等待逻辑。领取异常也必须归还。
5. 在无事务、无工作区票据、无 activeRuns 占用的情况下进入空闲等待。默认约 300 ms，对齐旧实现。若通知版本已变化或 running 已为 false 则直接重新判断。每次唤醒后按条件与剩余时间循环，使用 System.nanoTime 计算截止时间，避免 wait(0) 无限等待。
6. 被中断时按现有约定退出并恢复中断标志。不要把任务运行期间的取消误当作管理器永久退出。持续领取失败时可从 100 ms 逐步退避到 1 s，首次成功查询后复位。限频记录异常类别，不记录任务正文；不得因回写异常重跑工具。

### A3. 信号与锁的约束

- 空闲等待可以单独用一个监视器和通知版本号，也可以复用 admissionGate 并严格区分“有新工作”和“运行计数变化”。禁止仅在归还许可后直接 wait 而不检查版本。
- enqueue 成功提交后才推进版本并唤醒；阻塞转开放、项目根真正变化、关闭也要唤醒。不要因每次 RunPermit.close 的 notifyAll 就重查数据库。多 Worker 空闲时尤其要防止彼此循环唤醒。
- 版本读取与条件等待须正确同步。等待时不要持有 this、数据库连接事务、文件锁或另一个监视器。在等待监视器内部不调用 claimNext、文件 IO、外部回调或需要反向取得 this 的方法。核对 enqueue、cancel、close 的锁顺序。
- 本地通知解决响应延迟；超时复查负责其他 JVM 或其他管理器写入同一库、磁盘待恢复状态变化。不能永久阻塞在只接收本 JVM 通知的队列上。显式暂停应维持到检查通过，禁止用超时强行开放。
- 保留 owner、lease_until、execution 的校验。只改变领取节奏，不修改 SQL 归属、旧任务恢复、取消与续租语义。

### A4. 必测时序

用可控同步点让 Worker 查询为空后停在“尚未进入等待”的位置，此时入队，再放行 Worker。验证它发现版本变化并跳过等待。测试可注入较长等待窗口，用同步断言证明通知生效，避免依赖极短时间阈值。另测空闲 Worker 已进入等待后入队、关闭、恢复开始三条路径。不要靠 sleep 猜测线程位置。

## 3. 任务 B：统一待恢复目录安全检查

### B1. 共用一个只读组件

建议在 snapshot 包增加 PendingDirectoryInspector。由规范化的真实项目根构造固定目录，不接受命令行传入任意目录。沿用 SnapshotPathPolicy 对符号链接、Windows reparse point 和受控路径的规则。不要为了通过检查先对不可信子路径调用 toRealPath 再判断；要从可信工作区根向下逐级检查。

建议返回不可变结果，包括目录状态、已经验证的普通记录文件、异常条目、诊断原因、是否完整枚举。仅负责文件系统检查。保留以下分工。

- CLI 完整扫描负责 JSON 版本、操作 ID、来源日志、备份、检查点和撤销资格。保留 scanPendingOnStartup 与显式 rescan 的收尾能力。
- 后台和 HTTP 只判断能否安全进入，不需要解析全部历史。目录异常或存在未决条目时拒绝并给出简短原因，不能为了检查而清理记录、创建目录、启动快照或解除 CLI 的既有阻塞。
- 共享的是相同磁盘状态下的安全判断。CLI 在独占下核验并清理已完成记录后，比较各入口时应重新读取磁盘。不要把“存在文件”直接等同于“已确认应撤销”。

### B2. 统一规则

| 输入 | 判定 |
| --- | --- |
| 项目根有效，祖先全部已验证，某一级明确抛出 NoSuchFileException | 该受控目录尚未建立，磁盘层可放行；不覆盖已有进程内阻塞 |
| 各级均为普通目录且完整枚举为空 | 磁盘层可放行 |
| .simplecli、session-tree 或 pending 任一级为链接、目录联接、非目录或属性读取失败 | 拒绝，指出具体层级。禁止继续顺着异常祖先访问子路径 |
| 存在合法普通 JSON 记录 | 后台与 HTTP 拒绝；CLI 继续完整解析，判断待处理、异常或经核验可收尾 |
| 记录条目为链接、目录、无法读取，或枚举中途失败 | 拒绝。即便先读到健康条目，也不得根据部分结果解除保护 |
| 存在非 JSON 文件、临时文件或其他意外条目 | 先核对实际写临时文件协议。默认与现有后台一致保守拒绝，CLI 提供诊断。禁止悄悄删除或让两个入口一个放行一个拒绝 |

使用 NOFOLLOW_LINKS 逐级读取属性。Files.exists 或 isDirectory 的 false 不足以证明路径不存在。目录打开、迭代、关闭过程的 IOException、DirectoryIteratorException、权限异常均须明确处理。复用当前测试钩子或迁移到包内可注入的文件访问适配器，保证旧测试真实命中故障路径。不要污染其他并行测试。

检查 listPendingFiles、readPendingFile 等历史私有方法的真实引用，禁止新路径重新调用吞错版本。保留原有检查点、撤销锁内复核和文件写入安全校验。只读扫描无法消除外部程序在检查后替换目录的竞争，报告需说明边界。诊断不输出文件内容、历史消息或敏感绝对路径。

## 4. 验收矩阵

| 编号 | 场景 | 验收条件 |
| --- | --- | --- |
| A01 | 1 个 Worker、空队列、正常准入 | 预热后观察 5 秒，默认 300 ms 等待下最多 25 次空领取；确认仍会周期复查 |
| A02 | 4 个 Worker 同时空闲 | 同条件合计最多 100 次，不因票据归还互相唤醒查库。阈值仅用于无外部通知的受控测试 |
| A03 | 入队发生在空查询后、开始等待前 | 不丢唤醒，任务只执行一次 |
| A04 | 等待中本地入队与连续入队 | 及时唤醒，积压任务不逐条睡眠，最终结果完整 |
| A05 | 第二个实例向同一临时 SQLite 入队 | 不依赖同一管理器通知，首个管理器能在有界时间发现任务 |
| A06 | 空闲期开始恢复、阻塞后重新开放 | 空闲时无运行许可，阻塞期不领取，重新开放后无重复执行 |
| A07 | 注入连续 SQL 领取异常再恢复 | 异常重试有上限频率，任务不丢失，关闭能打断等待 |
| A08 | 关闭、取消、过期任务恢复与迟到结果 | 线程退出、无票据泄漏、租约与结果校验回归通过 |
| B01 | 各级缺失、正常空目录 | CLI、后台、HTTP 磁盘判断一致，未创建目录 |
| B02 | 三层路径分别替换成普通文件 | 全部拒绝，后台不领取，HTTP 假模型调用为零 |
| B03 | 三层分别指向空目录、非空目录或不存在目标的链接 | 全部拒绝，不读取链接目标记录；Windows 目录联接另测 |
| B04 | 合法 JSON、损坏 JSON、异常条目、非 JSON 残留 | 无静默放行，健康记录可诊断，不自动删除未知条目 |
| B05 | 逐级属性异常、打开失败、枚举过程中失败 | 失败不被当成空目录，原有阻塞不被清除 |
| B06 | 运行期间新增记录、完成处理后重扫；两个独立项目根 | 对应项目暂停并可恢复，另一个根不被错误阻塞 |
| B07 | 旧恢复命令、批准、故障补偿和任务领取测试 | 无新增失败，未向 HTTP、模型或微信开放撤销能力 |

真实链接测试如受权限限制，明确标记跳过原因，并用注入文件属性的确定性测试覆盖相同拒绝分支。不得把注入结果写成真实操作系统测试通过。

## 5. 验证、实验和交付

先运行既有用例作为基线，加入新测试后重复运行。PowerShell 在仓库根执行，按实际新增类名调整列表。核实 Surefire 的测试数量，避免未匹配测试仍然构建成功。

```powershell
git status --short --branch
git rev-parse HEAD
java -version
mvn -version
mvn test "-Dtest=DurableTaskManagerTest,TaskWorkspaceAdmissionTest,HeadlessTaskOutcomeTest,HeadlessRequestBudgetTest,RecoveryCommandHardeningTest,WorkspaceRecoveryHardeningTest,WorkspaceRestoreFailureTest,WorkspaceRestoreSafetyTest,SessionTreeWorkspaceIntegrationTest" "-DskipTests=false" "-Dsurefire.failIfNoSpecifiedTests=false"
mvn test -Pquick "-DskipTests=false"
git diff --check
git status --short
```

在相同机器、JDK、线程数、空库和磁盘条件下，每组先预热、再采集至少 5 个 5 秒窗口。报告 1/4 Worker 各自改造前后的空领取次数、目录检查次数、空闲 CPU 时间（不可用则说明）、首次入队至开始执行的延迟。响应延迟单独采样，列出样本数与中位数、P95。区分本地唤醒和跨实例定时发现。不要将查询次数减少直接当成 CPU 降低比例。性能实验与稳定性单测分开，不给 CI 加入脆弱的绝对 CPU 断言。

交付 docs/architecture/worker-idle-pending-directory-report.md。写清实际改动、两张关键时序图（领取等待与目录检查）、A01–B07 证据、原始数据位置、已知平台跳过、前后新增失败名单和剩余边界。若 quick 被上游历史问题中断，点名补跑受影响模块并说明。按 AGENTS.md 同步受影响的行为说明。最后向用户分别报告两项问题是否已复现、是否修复、测试与实测数据。不要在没有证据时声称所有平台通过。
