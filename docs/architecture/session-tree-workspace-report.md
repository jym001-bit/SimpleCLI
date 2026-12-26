# 会话树与工作区文件联动恢复：改造和实测报告

日期：2026-12-22。任务书：[`session-tree-workspace-task.md`](session-tree-workspace-task.md)。基线：`layered-refactor` 分支的 `4a8e3cd`；实施期间未切分支、未提交或推送，也未调用真实模型、Docker 或 Native AgentBench。所有涉及写入、回滚和清理的验证都只操作 JUnit 创建的临时项目、临时用户目录和隔离的独立快照库，**没有在真实项目上执行文件恢复**。

## 一、变更范围与使用方法

只为**本地普通交互终端（inline CLI）的 ReAct 完整轮次**建立可导航的对话节点。`/tree` 查看分支，`/switch <节点ID>` 只切对话；选中老节点后继续提问自然产生子分支，兄弟分支仍可选择。`/resume` 跨进程读取来源会话时固定来源记录的末尾序号，重启后仍能看见当时可访问的兄弟分支；`/clear` 后下一轮从新根开始。禁用记录或快照不可用时，普通聊天或仅对话切换仍可用，**不冒充能够恢复文件**。

- `ConversationLedger`（逐行追加的 JSONL 会话记录）、`SessionTreeIndex`（节点与父子关系索引）、`SessionProjection`（沿目标节点路径重建实际模型上下文）、`TreeSession`（严格写入节点和切换记录）组成对话树；原始日志格式不重写。正常轮次只保存范围和父节点，发生异常才按需写完整上下文检查点。
- `TreeCommandHandler` 处理树展示和严格命令参数，`InteractiveCliSession` 接入 `/tree`、`/switch`，成功切换时清除旧的“全部批准”状态；现有工具调用配对、外部来源对自动记忆的保护、手动/自动压缩和溢出恢复仍沿目标分支还原。帮助、补全、`README.md`、`ROADMAP.md`、`AGENTS.md`、`docs/agents-reference.md` 和相关文章已更新。
- `SnapshotService.runTreeTurn` 同步取得同一轮的 PRE/POST 快照（轮前/轮后文件状态）；`SideGitManager.findSnapshotExact` 在**独立 Git 快照库**里按完整提交 ID、轮次 ID、阶段只读核对。普通对话默认对应 POST，不从“最近 N 条”推测归属；模型和用户审批期间不持文件独占锁。工具受控写入的路径、大小和指纹跟随节点记录。
- `WorkspaceRestorePlanner` 只读算出当前已核对的文件基准、目标快照和磁盘之间的受控文件差异；`WorkspaceRestoreService` 只在本地终端明确回答 `yes`、预览再次核对一致并取得安全独占之后执行。逐项防止手改、误删、未跟踪文件占名、目录/软链/大小写别名冲突及受保护路径；不调用用户项目的 `git reset`/`git clean`，不更改用户 `.git`、分支、索引或暂存区。

实际交互示例（节点 ID 以 `/tree` 输出为准，以下是示意命令，**不是在真实项目演练恢复**）：

```text
/tree
/tree <节点ID>
/switch <节点ID>                # 仅切对话；磁盘内容、文件时间和文件基准不变
/switch <节点ID> --workspace    # 展示新增/修改/删除与冲突清单，再在本地输入 yes
/resume                         # 只恢复对话，不写文件
```

即使对话已选中目标节点，`/switch <节点ID> --workspace` 也能单独对齐文件。取消、无可交互终端、未知选项、目标不唯一、快照缺失或清单中任一冲突都会拒绝文件恢复；预览不展示文件正文、原始工具参数、推理或图片。Plan、Team、全屏、微信和后台任务保持旧行为，不写树轮次事件、不开放树形文件恢复；没有增加可供模型调用的树恢复工具。旧 `/restore N` 和 `revert_turn` 保留原含义，但执行后原文件基准失效，必须重新核对。

## 二、落盘事件示例（合成数据）

下面是**示意** JSONL（每行一个对象，ID 和提交哈希不是测试中的真实值，`messages` 在真实日志中保存完整的无 system 对话；不同路径的 `aborted` 和成功的 `tree_switch` 不是同一操作）。原有 `schemaVersion/sessionId/sequence/timestamp/event/mode/actor/source/message/metadata` 字段保持不变：

```jsonl
{"schemaVersion":1,"sessionId":"s-demo","sequence":1,"timestamp":1797900000000,"event":"turn_started","mode":"react","actor":"agent","source":"tree","message":null,"metadata":{"treeVersion":1,"turnId":"react-11111111-1111-4111-8111-111111111111","nodeId":"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"}}
{"schemaVersion":1,"sessionId":"s-demo","sequence":4,"timestamp":1797900000100,"event":"turn_committed","mode":"react","actor":"agent","source":"tree","message":null,"metadata":{"treeVersion":1,"nodeId":"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa","turnId":"react-11111111-1111-4111-8111-111111111111","kind":"turn","startSequence":1,"snapshot":{"turnId":"react-11111111-1111-4111-8111-111111111111","preCommitId":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","postCommitId":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","captured":true,"missingReason":"","inherited":false},"inheritedSnapshot":false,"externalContext":false,"legacyRestore":false,"toolWrites":[{"path":"a.txt","sha256":"示意指纹","size":2}]}}
{"schemaVersion":1,"sessionId":"s-demo","sequence":5,"timestamp":1797900000200,"event":"workspace_restore_started","mode":"react","actor":"agent","source":"workspace_restore","message":null,"metadata":{"treeVersion":1,"operationId":"op-1","targetRef":{"sessionId":"s-demo","nodeId":"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"},"sourceRef":{"sessionId":"s-demo","nodeId":"bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"},"targetSnapshot":{"turnId":"react-11111111-1111-4111-8111-111111111111","preCommitId":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","postCommitId":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","captured":true,"missingReason":"","inherited":false},"backupCommitId":"cccccccccccccccccccccccccccccccccccccccc","paths":["a.txt"]}}
{"schemaVersion":1,"sessionId":"s-demo","sequence":6,"timestamp":1797900000300,"event":"view_checkpoint","mode":"react","actor":"agent","source":"tree_switch","message":null,"metadata":{"treeVersion":1,"selectedRef":{"sessionId":"s-demo","nodeId":"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"},"previousRef":{"sessionId":"s-demo","nodeId":"bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"},"operationId":"op-1","mode":"workspace","externalContext":false,"messages":[{"role":"user","content":"示例问题"},{"role":"assistant","content":"示例回答"}],"workspaceBaseline":{"nodeRef":{"sessionId":"s-demo","nodeId":"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"},"snapshot":{"turnId":"react-11111111-1111-4111-8111-111111111111","preCommitId":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","postCommitId":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","captured":true,"missingReason":"","inherited":false}}}}
{"schemaVersion":1,"sessionId":"s-next","sequence":1,"timestamp":1797900000400,"event":"view_checkpoint","mode":"react","actor":"agent","source":"resume","message":null,"metadata":{"treeVersion":1,"selectedRef":{"sessionId":"s-demo","nodeId":"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"},"resumedFrom":"s-demo","sourceSessionId":"s-demo","sourceLastSequence":6,"operationId":"op-resume","mode":"resume","externalContext":false,"messages":[{"role":"user","content":"示例问题"},{"role":"assistant","content":"示例回答"}]}}
{"schemaVersion":1,"sessionId":"s-demo","sequence":7,"timestamp":1797900000500,"event":"workspace_restore_aborted","mode":"react","actor":"agent","source":"workspace_restore","message":null,"metadata":{"treeVersion":1,"operationId":"op-2","reason":"示例：应用失败且已安全补偿"}}
{"schemaVersion":1,"sessionId":"s-demo","sequence":8,"timestamp":1797900000600,"event":"workspace_baseline_invalidated","mode":"react","actor":"agent","source":"tree","message":null,"metadata":{"treeVersion":1,"reason":"旧快照恢复后需要重新核对"}}
{"schemaVersion":1,"sessionId":"s-demo","sequence":9,"timestamp":1797900000700,"event":"history_clear","mode":"react","actor":"agent","source":"slash_clear","message":null,"metadata":{"discardedViewMessages":2}}
```

`turn_started` 只划定范围，不发布节点；`turn_committed` 严格追加成功才发布。`source=tree_switch` 的检查点将目标对话、操作 ID、文件基准写在**同一条**记录中；仅对话切换的 `mode=conversation` 不带新文件基准。`source=resume` 固定来源的 `sourceLastSequence`。只读预览**不写**上述恢复事件。

## 三、锁顺序、失败补偿与重启

1. 预览只读，等待用户在本地明确回答 `yes`；进入 `WorkspaceActivity` 的空闲/恢复互斥状态，等已有异步快照退出。再次计算并核对计划指纹和当前选择；在模型调用和用户输入期间不占写锁。
2. 恢复经 `WriteCoordinator.withWorkspaceExclusiveLock` 取得锁，固定顺序为进程内 `workspaceGate.writeLock` → `osLockGate` → 项目 `.simplecli/write.lock` 的操作系统文件锁；写入批次与恢复共用协调器。恢复若取不到跨进程锁直接拒绝，**不沿用普通写入路径的降级行为**。锁内复核快照、路径、身份和文件原始字节，预览与执行不一致即停止。
3. 写入前创建并按完整提交 ID 核验 `PRE_RESTORE`（恢复前快照），再在隔离的私有目录保存本次要动的文件的无损备份；原来不存在的文件也记下来。持久化项目 `.simplecli/session-tree/pending/<operationId>.json`，随后严格追加 `workspace_restore_started`。任一步未成功，均不得开始改文件。
4. 逐项核对后用同目录临时文件与原子替换写普通文件，只删除清单中已确认且可备份的文件；记录执行进度并核验结果。全部完成后严格追加带同一 `operationId` 的 `tree_switch` 检查点才算提交，然后切换内存对话和文件基准。
5. 在第二个文件、删除后或**检查点落盘前**失败：停止后续写入，逆序只补偿本次确实改过、且当前字节仍等于本次写入结果的路径；核验原字节，记录 `workspace_restore_aborted`。若外部程序又改了文件，则不覆盖外部改动，保留备份和待恢复记录，阻止下一次冲突性恢复，提示用户明确处理。
6. 进程可能在原子替换后、记录进度前退出；新会话启动扫描**当前项目**的待恢复记录，按来源会话和操作 ID 查是否已经提交。未提交时给出受限撤销或手动处理的选择；已提交且磁盘等于目标时只做幂等收尾，不倒退成功的恢复。严格追加若“实际已写入但返回异常”，先回读 operation ID 决定成功/补偿，无法判定时暂停并保留记录；不能盲目重试。

文件系统操作与会话记录不是共同的原子事务。测试证明的是受管文件在给定故障点的补偿和保护，**不保证外部编辑器、Shell 或不合作进程并发写入时全局原子**；进程中断时也不会自动强行覆盖用户文件。

## 四、验收记录与复跑

测试环境：Windows 11、Oracle JDK 23.0.2、Maven 3.9.14；模型响应均由脚本化假模型给出。每个含文件恢复的测试使用 `@TempDir` 下的独立项目/快照/私有目录。每项可从仓库根运行下列模板，将表中选择器替入；`#` 后面是精确测试方法名，组合测试类以英文逗号分隔：

```powershell
mvn test "-Dtest=<表中选择器>" "-DskipTests=false" "-Dsurefire.failIfNoSpecifiedTests=false"
```

| 编号 | 本机验证结果（T01–T16） | 复跑选择器 |
| --- | --- | --- |
| T01 | **通过**。A→B、切回 A→C；再从 B 生成 B 的后续节点。假模型对 B 的请求看不到 C 的内容/摘要，反向也隔离。 | `SessionTreeProjectionTest#branchIsolationAndConversationSwitchViews` |
| T02 | **通过**。B 两次受控写入、C 图片与 `load_skill` 注入；工具 ID 各一次配对，图片转文字说明、最终推理不进恢复视图；反复切换不调用模型或重放工具。 | `SessionTreeAcceptanceTest#t02MultiToolImageAndInjectedSkillPairWithoutReplay` |
| T03 | **通过**。B 自动压缩并遇溢出后强制压缩/恢复，C 人工压缩生新节点；检查两份摘要、调用配对及分支不串。 | `SessionTreeAcceptanceTest#t03AutoCompactionAndOverflowRecoveryStayIsolatedFromManualCompactionBranch` |
| T04 | **通过**。选择 A 后退出；S2 恢复 S1、固定来源上界；S1 后续追加不能改变 S2，S3 恢复 S2 仍可到 S1 的分支，来源日志字节不变。 | `SessionTreeProjectionTest#crossRestartResumeUsesFixedBoundAndS3CanReachSourceBranches` |
| T05 | **通过**。清空、旧记录导入、尾部半行、中间坏行、失败轮次重建、取消、预算停止、关闭日志均有断言；不把不完整轮次发布为文件节点。 | `SessionTreeProjectionTest,ConversationLedgerTest,SessionResumeTest` |
| T06 | **通过**。重复 ID、环、断链、歧义短 ID、跨项目/非 CLI 来源、来源文件丢失时可验证后代保留；明确指定无效目标失败，健康分支仍可访问。 | `SessionTreeProjectionTest,TreeCommandHandlerTest` |
| T07 | **通过（注明边界）**。外部 MCP 内容经过摘要和分支切换后仍阻止自动记忆，干净分支不受污染；审批状态的清除行为由现有处理器测试覆盖，CLI 成功切换后调用清除的接线已核对；**未用真实终端做审批 UI 端到端测试**。 | `SessionTreeAcceptanceTest#t07ExternalSourceGuardPersistsAcrossCompactionAndBranchSwitch,RendererHitlHandlerTest,SwitchableHitlHandlerTest` |
| T08 | **通过**。上一轮轮后快照被阻塞时下一轮等待；完整提交 ID/阶段/轮次精确匹配；清理、列表上限、捕获失败和关闭快照均不发生错绑。 | `SnapshotBindingTest` |
| T09 | **通过**。临时项目 A/B/C 双向修改、新增、删除；默认仅对话切换文件内容与修改时间不变，确认后文件和基准同步，已选中节点仍可对齐文件。 | `SessionTreeWorkspaceIntegrationTest,TreeCommandHandlerTest` |
| T10 | **通过**。手改、用户删除、未跟踪占名、目录冲突、预览后变化均整批拒绝；项目真实 Git 的 HEAD、索引字节、分支、配置、`.git` 文件/目录未变。 | `WorkspaceRestoreSafetyTest,TreeCommandHandlerTest` |
| T11 | **可执行部分通过，平台能力有跳过**。穿越、大小写别名、路径保护/排除、嵌套 Git、CRLF、二进制字节往返及目录冲突均验证；软链父目录拒绝测试仅在系统能建符号链接时进入断言，本机无该权限；真实 Windows 目录联接也未单独建出来验证。 | `WorkspaceRestoreSafetyTest,WriteBatchSafetyTest` |
| T12 | **通过**。取消/无终端、任务进行中、同一进程写锁、独立 JVM 持有 `.simplecli/write.lock`、锁路径不可用均拒绝且文件不变；原并发写批次和跨 JVM 临界区测试通过。 | `TreeCommandHandlerTest,WorkspaceRestoreFailureTest#concurrentWriteBatchExternalLockHolderAndUnavailableLockRejectWithoutWrites,WriteBatchProcessLockTest` |
| T13 | **通过**。第二个文件、删除之后、检查点写入前故障均补偿；检查点已经落盘却返回异常时按操作 ID 识别为成功，不重复应用。 | `WorkspaceRestoreFailureTest` |
| T14 | **通过**。替换后未记进度、提交后未清记录的重启，二次扫描幂等；补偿时外部编辑的内容不被覆盖，未解决时保留备份。 | `WorkspaceRestoreFailureTest` |
| T15 | **通过**。300 个链式轮次、3 个旁支，303 节点、最深视图 600 条消息；50→100 与 100→200 的单位轮次日志增长近似一致，无正常轮次整段历史检查点。 | `SessionTreeAcceptanceTest#t15LargeTreeMetricsLinearGrowthAndDeepReplay` |
| T16 | **通过**。旧恢复、`revert_turn` 保留对话位置并使文件基准失效；快照清理只影响文件恢复；全屏清理仅提示，Plan/Team/微信不写树事件。 | `WorkspaceRestoreFailureTest#oldRestoreAndRevertTurnKeepPositioningButInvalidateTreeBaseline,SnapshotBindingTest#cleanedSnapshotsKeepConversationNodesSwitchableButRejectWorkspaceRestore,TuiSnapshotCleanTest,AgentConversationLedgerTest,WechatAgentSessionTest` |

各阶段记录：A 的基线 `output/session-tree-workspace/phase-a-baseline.log`：122 项，0 失败、0 错误、1 因本机无符号链接权限跳过；B 回归 `phase-b-regression.log`：133 项、同样 0/0/1；C、D、E 的相关用例见 `parser-completer-3.log`、`binding-2.log`、`failure-4.log`、`projection-4.log`、`acceptance-5.log`；最终详细点名复跑见 `final-targeted-detailed.log`，加入真正第二 JVM 持锁断言、完成文档后又运行 `final-targeted-post-report.log`：**188 项，0 失败、0 错误、1 跳过，构建成功**。真实第二 JVM 拒绝恢复另见 `real-jvm-lock-1.log`：1 项通过；审批状态处理另见 `approval-regression-1.log`：24 项通过。点名总数可能与各日志之和重叠，不累计宣称独立用例总数。

最终点名命令（根目录，最近一次结果 `final-targeted-post-report.log`）：

```powershell
mvn test "-Dtest=ConversationLedgerTest,SessionResumeTest,AgentConversationLedgerTest,AgentSessionResumeTest,AgentContextRecoveryTest,ConversationHistoryDualSummaryTest,SideGitManagerTest,CliCommandParserTest,WriteBatchConcurrencyTest,WriteBatchProcessLockTest,WriteBatchSafetyTest,SessionTreeProjectionTest,SnapshotBindingTest,WorkspaceRestoreSafetyTest,WorkspaceRestoreFailureTest,SessionTreeWorkspaceIntegrationTest,SessionTreeAcceptanceTest,TreeCommandHandlerTest,SimpleCliCompleterTest,TuiSnapshotCleanTest,WechatAgentSessionTest,CheckpointPairRegressionTest" "-DskipTests=false" "-Dsurefire.failIfNoSpecifiedTests=false"
```

**日常全套命令并未通过**：`mvn test -Pquick -DskipTests=false` 的 `quick-final-1.log` 在 `simple-tui` 停止：88 项中 1 失败（`TerminalMarkdownRendererTest.wrapsWideMultiColumnTableInsideTerminalWidth`）、15 错误（JDK 23 / Mockito 无法 mock JLine Terminal，涉及 `BottomStatusBarTest`、`InlineActivityDisplayTest`、`TerminalCapabilitiesTest`）；与改动前 `output/tool-concurrency/phase-d-quick-regression.log` 的具体失败方法名单**完全一致**，所以后续模块未在这次全套命令中执行。为检查后续模块，单独运行排除这些 TUI 类和已知慢套件的 quick 变体，`quick-non-tui-1.log` 到达应用模块：1,569 项，10 失败、28 错误、34 跳过，评测模块仍未运行；与早期 `output/refactor/baseline-20261212/logs/quick-failures.txt` 比对，37 个方法名相同，另一个 `TuiBootstrapTest.shouldUseTuiWhenRendererModeIsLanterna` 仅包路径在分层重构中变更，改动前 `output/refactor/stage4-kernel/reports-baseline-head/` 记录了同名方法的相同 Mockito 错误。其余失败包括本机路径/沙箱用例、图片 URI、索引及记忆旧例；**不能说 quick 全套通过，也不能据此声称评测包无故障**。没有为本任务修改这些无关旧用例或调用真实评测。

## 五、临时项目 A/B/C 双向演示与冲突证据

`TreeCommandHandlerTest.demoTempProjectTreeABidirectionalSwitchAndConflictRejection` 在临时项目中先写 A（`a.txt=A`），再在 A 之后写 B（`a.txt=B` 且新增 `b.txt=B-extra`），恢复 A 后写 C（`a.txt=C` 且新增 `c.txt=C-only`）。测试实际调用 `/switch <id> --workspace` 的处理逻辑、独立快照和真实临时文件；不是对本仓库项目执行回滚。`output/session-tree-workspace/final-targeted-1.log` 中的演示输出（每次 UUID 随机，这里保留该次短 ID）：

```text
DEMO step=switch-B-to-A node=01fda4cf a.txt=A b.txt.exists=false previewContainsBody=false
DEMO step=switch-C-to-B node=5d6f831d a.txt=B b.txt=B-extra c.txt.exists=false
DEMO step=switch-B-to-C node=162e1f9a a.txt=C c.txt=C-only b.txt.exists=false
DEMO step=hand-edit-conflict rejected=true ... a.txt=USER_HAND_EDIT c.txt=C-only selected=162e1f9a
```

最后手动把临时文件 `a.txt` 改成 `USER_HAND_EDIT`，再试图从 C 恢复 A；只读预览明确给出“工作区文件已被手动修改，与基准和目标都不一致: a.txt”，命令拒绝且**没有询问确认、没有写入任何文件、节点仍为 C**。`previewContainsBody=false` 同时验证预览不泄露文件正文；其他 B/C 专属文件在对应分支返回时增删一致。故障补偿的真实临时文件断言另由 T13/T14 覆盖。

T15 的最近一次详细复跑：`nodes=303`、`ledgerBytes=8190859`、50→100 多 1,362,650 字节、100→200 多 2,725,735 字节，约 27.25 KB/轮；本机加载约 27 ms、最深路径回放约 3 ms。这些是**单机一次测量**，不当作跨平台性能保证。

## 六、兼容性与剩余边界

- 老 JSONL 日志沿旧规则读取，不重写源文件；无树事件时导入一个只读旧根。对损坏尾行容错，对中间坏行失败；禁用日志不影响普通聊天但不开放可靠树导航。模型请求仍用已有的 `conversationHistory`，不增加第二份对话状态。
- `Plan`/`Team`/全屏/微信/后台沿用原消息记录和快照入口，不写树轮次或树恢复事件；全屏 `/snapshot clean` 不执行清理；旧 `/restore`、`revert_turn` 不切聊天分支。原工具并发、压缩/溢出恢复已有回归测试覆盖，未改它们的权限含义。
- 当前仅在 Windows 11、JDK 23 上实测；Linux、macOS 和其他文件系统尚未执行这些恢复场景。此 Windows 环境不允许 `Files.createSymbolicLink`：`WriteBatchSafetyTest.symlinkAliasUsesTheSameResourceAndNeverEscapesWorkspace` 跳过，恢复用例里的符号链接父目录断言也因条件不成立而没有运行；Windows junction/子模块的真实构造、断电损坏时的持久化保障、跨机性能均尚未实测。路径校验与保守拒绝逻辑有单元覆盖，不把未执行的平台测试说成通过。
- 不做真实 Git 分支、合并、远端同步、跨项目导入或自动生成分支摘要；不提供模型可调用的树恢复工具。外部程序的并发写入、系统不支持的原子替换/文件类型、无法解释的快照断点会阻止或限制联动恢复，而不是强行覆盖。快照清理后保留对话树，但相关节点不能恢复文件。长期保存的原始日志和受控备份可能含敏感内容，应按已有用户目录权限管理。
- 后续扩展（可选分支摘要）：`/switch` 和 `/switch --workspace` 在离开分支有可总结内容时可询问一次三态选择，只有用户明确选 1 才调用一次不带工具的只读摘要模型；摘要挂成原目标下的独立 `branch_summary` 子节点并随同一个 `tree_switch` 检查点持久化，不改文件、不改原目标视图、不留下孤儿节点。实现、A/B/C 演示与测试证据见 `docs/architecture/branch-summary-report.md`。

最后执行 `git diff --check` 无空白错误（本机 Git 有 LF→CRLF 提示）；未提交、未推送，保留了其他未跟踪文件。报告只记录本次实际测试与已知缺口，不将设计目标当成测试结果。
