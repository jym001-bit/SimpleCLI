# 第 24 期：会话树与工作区联动恢复

> 期号说明：第 23 期已分配给「微信 iLink 通道」（见 `docs/phase-23-wechat-channel.md`），本功能为第 24 期。任务书：`docs/architecture/session-tree-workspace-task.md`；逐项实测数据与证据见交付报告 `docs/architecture/session-tree-workspace-report.md`，本文不重复罗列测试日志，只写设计结论和用户视角的行为。

## Summary

- 只有**默认本地 inline CLI 的 ReAct 完整轮次**建立可导航的对话树节点：每轮严格追加 `turn_started` / `turn_committed`，节点保存父子关系、精确快照引用和受控工具写入指纹（路径 + SHA-256 + 大小）。
- `/tree` 查看当前项目的会话树和节点详情；`/switch <节点ID>`（完整或唯一短 ID）默认只切对话，不碰工作区文件；选中旧节点后继续提问自然产生子分支，兄弟节点保留。
- `/switch <节点ID> --workspace` 先只读预览受影响文件、冲突和排除项，只有在本地终端明确输入 `yes` 才执行文件恢复；取消、无终端、歧义目标、快照缺失或任一冲突都整批拒绝。
- 文件恢复走独立 `PRE_RESTORE` 备份 + 项目级待恢复记录 + 同目录临时文件原子替换；失败逆序补偿、崩溃后按操作 ID 幂等收尾；不改用户 Git 的 HEAD、分支、索引、暂存区、配置或项目 `.git`。
- 中断后的待恢复记录由启动扫描分三种状态处理：CLEAN（可运行）、PENDING（存在有效未提交操作）、FAILED（目录、记录或来源日志无法确认）；只有完整复扫为 CLEAN 才解除保护。本地交互式 CLI 用 `/recovery` 查看、`/recovery inspect <ID>` 看详情、`/recovery undo <ID>` 预览并本地输入 `yes` 撤销、`/recovery rescan` 修复后重扫。
- Plan、Team、全屏界面、微信和后台任务保持原行为，不写树事件也不开放恢复；后台任务和 HTTP/无界面入口按实际项目根在领取或运行前复核磁盘待恢复状态，检查未通过时不领取、不调用模型，问题修复后无需重启即可继续。没有增加模型可调用的树恢复工具。旧 `/restore`、`revert_turn`、`/snapshot clean` 保留原语义。

## 用户能做什么

在同一个需求上尝试两种方案的典型流程（示意，节点 ID 以 `/tree` 实际输出为准）：

```text
/tree
A   确定缓存接口
└─ B   实现 Redis          当前对话 · 最近已核对的文件基准

/switch A --workspace
    预览将修改 Cache.java、移除 RedisCache.java
    在本地终端确认后才生效
接着输入：用 Caffeine 实现同一个接口

/tree
A   确定缓存接口
├─ B   实现 Redis
└─ C   实现 Caffeine      当前对话 · 最近已核对的文件基准

/switch B              仅切对话，不写工作区；提示磁盘仍以 C 为最近基准
/switch B --workspace  即使当前对话已是 B，也允许单独对齐文件
```

| 命令 | 对话 | 工作区 |
| --- | --- | --- |
| `/tree [节点ID]` | 显示当前树、当前节点、来源、时间、标题、快照可用性及缺失原因 | 只读，不捕获快照、不初始化缺失的快照库 |
| `/switch <节点ID>` | 严格保存目标视图并切换；下一轮成功后自然产生子节点，兄弟保留 | 不写文件，显示对话与文件可能不一致 |
| `/switch <节点ID> --workspace` | 文件恢复核验成功后切换，失败保留原对话 | 先预览再显式确认；拒绝、超时、无交互终端一律不执行 |
| `/resume [序号或会话ID]` | 保持同项目历史会话选择，恢复最后一次成功选定的节点及可访问分支 | 始终不写文件 |
| `/clear` | 下一轮从新根开始，旧记录保留，须显式选回 | 不写文件 |
| `/restore N`、`revert_turn` | 保留原基于轮前快照的含义，不擅自切对话 | 操作后使文件基准失效，下次联动恢复重新核验 |
| `/recovery` | 只读列出当前项目扫描状态、待恢复记录 ID、时间、来源状态、影响文件和备份可用性 | 只读，不创建、不清理、不解锁 |
| `/recovery inspect <ID>` | 只读显示来源会话、备份可用性、逐路径分类（仍等于写入结果/已还原/外部修改）和禁止操作原因 | 只读，不打印文件正文或密钥 |
| `/recovery undo <ID>` | 先只读预览，本地输入 `yes` 后只撤销仍等于本次写入结果的未提交路径；已提交/已中止不反向处理，UNKNOWN 禁止撤销 | 锁内复验记录与路径指纹，外部修改不覆盖；冲突时保留记录与备份 |
| `/recovery rescan` | 修复目录权限或人工处理后重新检查；只核验和收尾已完成操作，不自动重做或撤销 | 扫描失败保持阻塞，只有完整复扫 CLEAN 才恢复任务准入 |

## 历史模型与三种身份

- **会话 ID**：一次 CLI 进程对应一个 JSONL 日志文件，新进程仍写自己的日志，禁止两个进程共同续写旧文件。
- **节点 ID**：一次已提交的可恢复对话状态，随机 UUID；父引用包含来源会话和完整节点 ID。显示用唯一短前缀，内部不用行号、时间戳或 Git 短哈希做主键。
- **轮次 ID**：贯穿本轮日志、工具执行和 PRE/POST 快照；保存独立快照库的完整提交 ID 和阶段，不能从「最近 N 条快照」推算。

当前对话节点和「最近核对过的工作区快照基准」分开保存：基准只是比对参照，不能证明文件现在仍未改。只切对话不改基准。

### 追加事件

在既有 JSONL 会话记录（`schemaVersion/sessionId/sequence/event/mode/actor/source/message/metadata`）上新增事件，字段合成示例见交付报告第二节：

- `turn_started`：turnId、预分配 nodeId、parentRef、起始序号；只标记范围，不移动当前节点。
- `turn_committed`：nodeId、turnId、准确消息区间、快照引用或缺失原因、外部来源标志、受控 `toolWrites`；严格追加成功才发布节点并选中。
- `view_checkpoint`（`source=tree_switch`）：selectedRef、previousRef、operationId、模式（conversation/workspace）、完整目标视图，联动模式附 `workspaceBaseline`；选中指针与视图写在同一条严格记录里，避免两条记录只成功一半。
- `view_checkpoint`（`source=resume`）：`sourceSessionId`、`sourceLastSequence` 固定来源上界，S1 后续追加不改变 S2 的树。
- `history_clear`：清空当前选中点，下一轮父节点为空；不复活 clear 之前的分支。
- `workspace_restore_started` / `workspace_restore_aborted`：操作 ID、源/目标、备份提交、受控变更清单；成功的 `tree_switch` 检查点兼作完成标记。
- `workspace_baseline_invalidated`：旧 `/restore`、`revert_turn` 等操作使基准失效。

正常轮次只保存范围与关系，不每轮复制整份消息列表（避免日志平方增长）；索引构建接近线性，内存只维护节点/子节点索引与指针。

## 快照绑定与恢复流程

### 捕获时机

```text
分配 turnId 和 parentRef
  → 短独占内捕获本轮 PRE_TURN
  → 释放锁，运行模型与工具，等待真实写入结束
  → 独占内捕获同一 turnId 的 POST_TURN
  → 校验项目、阶段、完整提交 ID
  → 严格追加 turn_committed，成功后发布节点
```

- `SnapshotService.runTreeTurn` 按项目串行捕获；不重复捕获（先异步一次、建树再补一次是禁止的）。
- 模型调用、用户审批、整轮工具执行期间**不持工作区独占锁**。
- 捕获失败、快照关闭、被清理或无权访问：对话节点照常发布并记录明确原因（仅能恢复对话）；对话默认对应 POST_TURN，PRE_TURN 只用于计算本轮差异。
- `SideGitManager.findSnapshotExact` 按完整提交 ID + 阶段 + turnId 只读精确查找；列表上限只影响显示，不能据此断言提交不存在；只读查询不会初始化仓库或写 exclude 文件。

### 联动恢复（`WorkspaceRestorePlanner` + `WorkspaceRestoreService`）

以最近核对的基准 S、目标快照 T、当前磁盘 W 三方逐路径比对，先判断整个计划、有冲突整批拒绝：

| 条件 | 行为 |
| --- | --- |
| S=T 或 W 已等于 T | 无需写入，保留用户无关修改 |
| S 不存在、T 普通文件、W 不存在 | 预览新增，确认后创建 |
| S、T 都存在且不同、W 与 S 一致 | 预览替换，确认后恢复 T |
| S 存在、T 不存在、W 与 S 一致 | 仅在可备份且逐项列明时允许删除；禁止整目录递归删除 |
| W 与两边都不同、用户删除、未跟踪占名、目录冲突 | 标明冲突整批拒绝，不提供默认强制覆盖 |

- 锁顺序：`workspaceGate.writeLock → osLockGate → .simplecli/write.lock`（经 `WriteCoordinator.withWorkspaceExclusiveLock`，与写入批次同协议）；取不到跨进程锁直接拒绝，不沿用普通写入的降级。
- 写前：创建并核验 `PRE_RESTORE` 快照 + 私有无损备份（用户主目录下）+ 项目级待恢复记录 `.simplecli/session-tree/pending/<operationId>.json` + 严格 `workspace_restore_started`；任一失败不改文件。
- 应用：逐项重验后同目录临时文件原子替换，同步 `WriteCoordinator` 冲突状态，逐项记录进度。
- 提交：全部核验后严格追加带 operationId 的 `tree_switch` 检查点才算提交，再发布内存状态。
- 失败/崩溃：逆序只补偿本次实际写入且当前内容仍等于本次结果的路径；外部再次修改不覆盖；新进程扫描当前项目待恢复记录，按 operationId 判定「已提交幂等收尾 / 可补偿回滚 / 需人工处理」，不偷偷重做。
- 扫描异常处理：使用不跟随链接的属性读取并检查目录类型、不安全链接和枚举中途失败；损坏 JSON、未知版本、项目或操作 ID 不符、来源日志不可读、提交结果不确定都按 FAILED 保留记录、备份和诊断，不当作 CLEAN，也不显示记录正文。清理已完成记录先删记录、确认成功后再删私有备份，失败时保留证据并提示 `/recovery rescan` 重试。
- 统一目录检查：CLI 完整扫描、后台 Worker 准入和 HTTP 无界面入口共用只读组件 `PendingDirectoryInspector`，从项目根逐级检查 `.simplecli`、`.simplecli/session-tree`、`.simplecli/session-tree/pending`，不跟随链接；识别符号链接和 Windows 目录联接（`BasicFileAttributes.isOther()`），任一层不是普通目录、属性/打开/枚举/关闭失败、存在 JSON 记录、异常条目或非 JSON/临时残留都保守拒绝并保留原样。组件不创建目录、不删除记录、不解析 JSON；检查通过后外部程序替换目录/链接的竞争窗口仍需由写入锁和锁内复核约束。
- 后台任务准入：InteractiveCliSession 先把任务管理器置为检查中再运行启动扫描，扫描结论为 CLEAN 才开闸；任务管理器领取前登记短期运行票据，检查中、PENDING、FAILED、恢复中不领取、不调用模型；空闲 Worker 不占票据，恢复开始前等待已在跑任务真实结束。领取与新增任务还会按实际项目根复核磁盘，其他 JVM 新产生的待恢复记录同样会暂停领取；不同项目状态互相隔离，全局任务库位置不放宽。空闲 Worker 归还许可后约有界等待 300 ms，本地入队/解除阻塞/根变化/关闭才唤醒，跨实例写入最多约 300 ms 超时复查发现；连续领取 SQL 异常按 100 ms→1 s 退避并限频只记异常类名。
- 撤销确认绑定：预览把记录内容指纹和涉及路径当前指纹绑定为一次性确认对象，等待输入时不持锁；进入恢复互斥、等待异步快照退出并取得跨进程独占锁后重新读取记录和文件指纹，任一项变化则整次取消。补偿途中再次中断后重启可继续，已恢复的路径跳过，第三方修改不覆盖。

### 冲突与路径防护

手改目标、用户删除、未跟踪文件占名、目录/文件冲突、预览后磁盘变化、受保护/排除路径（`.git`、嵌套 Git 元数据、`.simplecli` 配置、`write.lock`、历史目录、快照库、密钥类文件）、符号链接/目录联接、父目录穿越、Windows 大小写别名、子模块、无法无损往返的换行/二进制——全部拒绝并说明原因。预览不输出文件正文、推理内容、密钥、完整工具参数或图片。

### 确认规则

- 确认与计划指纹绑定：目标、源、工作区或快照变化即失效，须重新预览。
- 只认本地终端逐字输入 `yes`；默认取消。模型 auto、工具「全部批准」、远端指令都不能继承为确认。
- 切换成功后 `InteractiveCliSession` 清空旧「全部批准」状态（`clearApprovedAll`），不回放历史权限。

### 可选分支摘要（`/switch` 扩展）

- 跨分支切换（普通或 `--workspace`）且离开分支有可总结内容时，只询问一次三态选择：`1` 生成摘要并切换（唯一会调用摘要模型的选项）、`2` 直接切换（默认，空回车也是 2）、`3` 取消；非法输入重新询问，EOF/`Ctrl+C`/异常按取消，旧四参调用入口默认不摘要。
- 使用独立只读模型请求：不给工具、不进入 ReAct、不向会话追加临时消息；材料只取当前选中节点到最近公共祖先之间已提交的 `react/agent` 轮次，排除公共祖先、目标分支、压缩/分支摘要节点、已有摘要和内部注入；超长材料按完整轮次从新到旧截断并标注。
- 结果挂在原目标节点下的独立 `branch_summary` 子节点（不改文件、继承目标快照），与原目标和最终视图在同一个严格追加的 `view_checkpoint`（来源 `tree_switch`，带 `operationId` 与 `branchSummary` 元数据）中提交。原目标视图不含摘要；直接打开原目标或切回原节点无污染；后续轮次和重启恢复恰好继承一份摘要；重复切换不会递归总结旧摘要。
- 联动恢复顺序：只读预览 → 冲突直接拒绝（不询问摘要、不花 Token）→ 选择摘要意向 → 输入 `yes` 确认文件 → 锁外生成摘要 → 锁内重新核验后在最终检查点合入同一份摘要。摘要不改文件，不生成额外快照；失败或容量不足（目标视图加摘要超过模型窗口预留）不提交，不删除目标原文，也不留下摘要节点。

## 兼容性边界

- 旧日志（无树事件）沿原 `SessionResume.rebuild` 回放，导入一个只读旧根节点，允许从它分叉，不伪造 Git 关联；源日志不重写。
- 尾部半行容错恢复，中间坏行直接失败；严格追加「已落盘但返回异常」时按 operationId/nodeId 回读判定，不盲目重试。
- 压缩（自动/溢出/手动 `/compact`）归属轮次内部；空闲手动压缩生成继承父快照的压缩节点（未重新捕获）；外部来源保护沿路径聚合，压缩后仍生效。
- `/snapshot clean` 存在未完成恢复或全屏界面时拒绝；全屏 `/snapshot clean` 只预览提示，不执行清理。
- 微信、后台、Plan、Team、全屏不写 `turn_*` / `workspace_restore_*` 事件（有测试断言）；`/recovery` 与撤销入口只在默认本地 inline CLI 开放，不能通过命令参数、管道、模型 auto 或旧批准确认。
- 剩余限制：多个 SimpleCLI 实例仍共用一个默认 SQLite 任务库，任务没有独立项目字段，后台执行按实际工作目录判断；非协作的外部 Shell 或编辑器写入不在跨进程锁保护内，检测到冲突时只拒绝覆盖，不承诺全局文件系统事务。POSIX 权限拒绝场景在 Windows 上以故障注入模拟，真实 Linux/macOS 文件属性和目录联接仍需在其他平台复验。
- 不做：真实 Git 分支/合并/远端同步、跨项目导入、自动生成分支摘要（`/switch` 时用户明确选 1 才生成一次可选参考摘要，详见 `docs/architecture/branch-summary-report.md`）、`/fork`（选中旧节点继续提问即分叉）。

## 复跑与验收（摘要）

T01–T16 全部有对应 JUnit 断言测试（假模型 + `@TempDir` 临时项目 + 隔离快照库），逐项结果、复跑选择器、阶段日志与 A/B/C 双向切换演示（含手改冲突拒绝证据）见 `docs/architecture/session-tree-workspace-report.md` 第四节。最终点名回归：**188 项，0 失败、0 错误、1 平台跳过**（本机无创建符号链接权限）；`mvn test -Pquick` 因既有 `simple-tui` 的 JDK 23/Mockito 失败未整体通过，失败名单与改动前一致（详见报告）。未验证平台（Linux/macOS、真实目录联接）与剩余限制在报告第六节。

```bash
mvn test "-Dtest=SessionTreeProjectionTest,SessionTreeAcceptanceTest,SnapshotBindingTest,WorkspaceRestoreSafetyTest,WorkspaceRestoreFailureTest,SessionTreeWorkspaceIntegrationTest,TreeCommandHandlerTest,TuiSnapshotCleanTest" "-DskipTests=false" "-Dsurefire.failIfNoSpecifiedTests=false"
```

## Assumptions

- 仅 Windows 11 + JDK 23 实测；符号链接与真实目录联接用例因本机权限未执行。
- 文件恢复只处理「受控工具写入」记录在案的普通文件；来源不明、未跟踪或敏感内容保守跳过或整批拒绝。
- 多文件写入与日志追加没有共同原子事务；证明的是受管文件在给定故障点的补偿与保护，不承诺外部编辑器/Shell 并发写入时的全局原子性。
- 外部程序（编辑器、其他终端）不受 `WriteCoordinator` 约束，写前逐项重检身份与内容，检测到变化即停。
- 快照被清理后对话节点仍可切换，但不能联动恢复文件；此时只能继续对话或重新捕获基准。
