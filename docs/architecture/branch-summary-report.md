# `/switch` 分支切换可选摘要：实现说明与实测报告

## 一、做什么、怎么用

同一个需求先在一个分支里试了方案、后来想回到分叉点换另一条路时，可以在 `/switch` 切换节点时让 SimpleCLI 把“刚才那条离开的分支”整理成一段摘要，挂到目标节点下面作为**参考子节点**。它只是历史参考：不是新任务、不是用户授权、不是工作区快照，也不会改任何文件。

操作方式（普通切换和 `--workspace` 都一样）：

```text
当前节点  d45ef6  尝试 Session 登录
目标节点  b23cd4  设计登录接口
离开分支有 2 个对话轮次。是否将探索经验带到目标分支？
  1  生成摘要并切换（会调用摘要模型）
  2  直接切换（默认）
  3  取消切换
请选择 [2]
```

- 输入 `1` 才会调用一次摘要模型；输入 `2` 或直接空回车是直接切换，**零摘要调用**，和以前完全一样；输入 `3`、`Ctrl+C` 或输入中断会取消整个操作。
- 输入其他内容会重新询问；旧的四参数调用入口（没有选择回调）直接按“不摘要”处理。
- `--workspace` 的顺序是：先只读预览文件差异；有冲突直接整批拒绝（这时不询问摘要、不花摘要 Token）；没有冲突再选摘要意向；再在本地终端输入 `yes` 确认文件恢复；两个选择都完成后、在工作区独占锁外面请求摘要模型；最后锁内复核并把同一份摘要写进最终切换检查点。
- 只有跨分支且离开分支有可总结内容时才询问；当前节点就是目标、从祖先切到后代、或只有旧摘要节点可总结时都不询问、不调用模型。`--workspace` 里“同一节点对齐文件”的旧行为保持不变。

## 二、设计思路（怎么从 Pi 借鉴、又哪里不同）

参考源码（只读）看了 Pi 的 `navigateTree`、`branchWithSummary`、`collectEntriesForBranchSummary`、`prepareBranchEntries`、`generateBranchSummary`：

- 取材先从当前叶子和目标节点各自回父链，找到**最近公共祖先**（LCA，两条路径最后共同的那个节点），只总结离开的一侧。
- 材料超长时从最新往旧按完整轮次保留，并标注截断。
- 摘要用独立的只读请求，不进入 Agent 主循环，不给工具。

SimpleCLI 的落点（首版保持简单、不改旧接口）：

1. **一次检查点表达摘要节点**：Pi 会先写一个摘要条目、再把叶子移到摘要条目。SimpleCLI 的日志只允许严格追加，且有“操作 ID 回读”的约定；如果分两次写，进程崩溃可能留下孤立摘要。这里把“摘要内容 + 原目标引用 + 来源节点 + 最终视图 + 选中摘要节点”全部放进**原来那条 `tree_switch` 的 `view_checkpoint`（视图检查点，一条只追加的 JSONL 记录）**里。摘要节点由读取方从检查点派生，检查点没写成功就没有摘要节点，天然没有孤儿。
2. **摘要节点是“视图继承”节点**：节点类型 `branch_summary`，父节点是原目标节点 F，自身不捕获快照、标记为继承父快照，不改文件、不生成虚假的工具写入指纹。目标节点 F 原样保留；直接打开 F 或切回原节点都不含摘要。摘要节点的子节点（后续继续提问产生）在重建视图时先得到 F 的视图，再追加一条带 `[离开分支的探索摘要]` 标记的 user 消息和一条固定确认 assistant 消息（保持角色交替，和压缩摘要的确认消息一致），所以正好一份。
3. **材料只读原始轮次**：不拼接各节点的完整重建视图，而是按节点自己的消息范围 `[startSequence, commitSequence)` 读取 `turn_started` 和 `turn_committed` 之间的原始 `react/agent` 消息，过滤 system、内部注入、压缩摘要、旧分支摘要；跳过压缩节点、旧会话根和 `branch_summary` 节点。这样不会把公共祖先、目标分支、检查点整份视图或旧摘要重复带进来，也不会递归总结旧摘要。
4. **失败与容量**：摘要生成失败/超时/空结果/模型意外返回工具调用/输出被截断时，说明原因并让用户重选“1 重试（最多再试一次）/ 2 直接切换 / 3 取消（默认）”。目标视图加摘要后如果超过模型上下文窗口预留（窗口减 4096），拒绝提交并让用户改直接切换或取消，**绝不删除目标原文**。生成失败或取消都不写检查点、不换内存视图、不动文件。

## 三、代码改动清单

新增：

- `simple-coding-agent/src/main/java/com/simplecli/history/BranchSummaries.java`
  - 材料收集 `collect`（公共前缀找 LCA、按节点原始范围取消息、过滤规则、跳过原因与是否向用户解释）、三态枚举 `Choice`、`SummaryAttachment`、终端交互解析/默认值/非法输入重问 `parseChoiceInput` / `chooseFromInput`、切换与失败提示文案、摘要消息拼装 `attachSummary`。
- `simple-coding-agent/src/main/java/com/simplecli/history/BranchSummarizer.java`
  - 独立只读摘要请求：复用 `ConversationHistoryCompactor.renderSummaryChunks` 做消息序列化，单条 12,000 字符、总输入 48,000 字符、输出 8,000 字符上限；按完整轮次从新到旧截断并标注；`chat(request, null)` 不给工具，不写历史；用量通过回调交给 `Agent.recordAuxModelUsage`；处理取消、超时/异常、空结果、工具调用和输出截断。
- `simple-coding-agent/src/test/java/com/simplecli/cli/BranchSummarySwitchTest.java`（10 个用例，含 1 个可复现演示）。
- `docs/architecture/branch-summary-report.md`（本文件）。
- `output/branch-summary/final-targeted-1.log`、`output/branch-summary/demo-1.log`（本次实际命令输出留档）。

修改：

- `history/TreeSession.java`：`appendSwitchCheckpoint` 增加带 `BranchSummary` 的重载；校验摘要字段与节点 ID 唯一；检查点元数据写入 `branchSummary`（`nodeId`、`kind=branch_summary`、`targetRef`、`sourceRef`、`summary`、`truncated`），`selectedRef` 指向摘要节点；`workspaceBaseline.nodeRef` 仍是原目标节点；旧四参/五参入口继续可用。
- `history/SessionTreeIndex.java`：从 `tree_switch` 检查点派生 `kind=branch_summary` 节点（父为原目标，继承快照），标题注明来源短 ID；重复/缺字段记录给出警告并跳过。
- `history/SessionProjection.java`：投影 `branch_summary` 节点时从该检查点读出摘要，追加摘要消息和确认消息，并合并外部来源上下文标记。
- `snapshot/WorkspaceRestorePlanner.java`：核对路径连续性时把 `branch_summary` 和空闲压缩节点一样视为“不改文件”，下一个节点仍以目标节点状态为起点。
- `agent/Agent.java`：新增 `getLlmClient`、`recordAuxModelUsage`、`switchConversationWithSummary`、带摘要的 `commitWorkspaceSwitch`；提交前复核生成摘要期间选中节点未变、检查上下文容量；检查点成功后才替换内存视图（清压缩缓存、用量估算、外部来源追踪，与原有切换一致）。
- `snapshot/WorkspaceRestoreService.java`：`apply` 增加带摘要的重载；锁内重新核验计划指纹和当前选中节点；最终提交把同一份摘要传给 `commitWorkspaceSwitch`，不在锁内重新生成；失败沿用原有补偿、待恢复记录和幂等收尾。
- `cli/TreeCommandHandler.java`：五参数 `handleSwitch`（旧四参数委托，行为不变）；对话与联动流程接入摘要询问、失败重选、摘要生成与结果说明；`/tree` 显示“分支摘要”标签、“不改文件（继承目标节点快照）”和节点详情说明。
- `cli/InteractiveCliSession.java`：`/switch` 传入 `BranchSummaries.chooseFromInput(lineReader::readLine, prompt)` 作为选择回调。
- `memory/ConversationHistoryCompactor.java`：把已有的 `renderSummaryChunks` 改为 `public static` 并加说明，供摘要输入序列化复用。
- 文档与帮助：`README.md`、`AGENTS.md`、`docs/agents-reference.md`、`docs/phase-24-session-tree-workspace-restore.md`、`docs/architecture/session-tree-workspace-report.md`、`CliStatusDisplay` 斜杠提示、`SimpleCliCompleter` 补全说明。

## 四、摘要如何跨重启保留

1. 选中节点、目标节点、摘要内容、来源节点、是否截断、原目标快照基准（联动时）都写进**同一条** `view_checkpoint` 记录（来源 `tree_switch`，带 `operationId` 和 `mode=conversation|workspace`）。写成功后才更新内存里的对话视图；写结果不确定时沿用原有 `operationId` 回读逻辑。
2. 重启后 `SessionTreeIndex.load` 重新读日志，看到 `branchSummary` 就生成对应的 `branch_summary` 节点，并把 `selectedRef` 恢复成该摘要节点；`SessionProjection` 沿父链投影：先得到原目标的完整视图，再追加摘要消息和确认消息，所以恢复出来的对话里摘要恰好一份。
3. `/resume`（`SessionResume`）走同一套 `SessionTreeIndex` 和 `SessionProjection`，导入新会话时同样能看到摘要节点；旧日志没有这些字段，继续按旧规则读取，不受影响。
4. 后续在这个摘要节点下继续提问：新节点的父节点是摘要节点，路径中先包含原目标，再包含摘要节点，模型看到正好一份；直接切回原目标节点则不含摘要。

## 五、可复现的 A/B/C 演示（假模型 + 临时项目）

演示测试全部使用临时项目目录（`@TempDir`）和可记录请求的假模型，不对当前开发仓库做恢复，也不调用真实模型 / 不消耗任何 API Token。复现命令（从仓库根目录）：

```bash
mvn -pl simple-coding-agent -am test "-DskipTests=false" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dtest=BranchSummarySwitchTest#demoDirectSummaryAndConflictRejection"
```

场景：A“设计登录接口”写 `a.txt=A`；B“尝试 Session 登录”写 `a.txt=B`；联动恢复到 A 后 C“实现 JWT 登录”写 `a.txt=C`。

1. **直接切换 C→B**：用空回车走默认选项 2。
2. **工作区冲突拒绝**：把临时 `a.txt` 手动改成 `USER_HAND_EDIT`，再尝试 B→A `--workspace`。
3. 把临时文件恢复为 `C` 后，**带摘要切换 B→C**：选 1 生成摘要。

本次实际输出（保存于 `output/branch-summary/demo-1.log`；终端编码把表情符号显示成了 `?`，内容未改）：

```text
DEMO step=direct-switch node=970c75ba summaryModelCalls=0 markerCount=0 a.txt=C
DEMO step=workspace-conflict-reject rejected=true summaryPromptAsked=0 summaryModelCalls=0 a.txt=USER_HAND_EDIT output=? 联动恢复预览（只读计算，尚未修改任何文件）|   目标节点: demo-branch-summary-session:5c4c0ce3|   目标快照: 轮次 react-6f2965fc-7790-4980-aafa-339f43136d97 · POST c580ec6bbb（完整 c580ec6bbbb95ac7eb1c1ee5f8a61f0d238eda9c）|   当前文件基准节点: demo-branch-summary-session:c34721a7|   基准快照: 轮次 react-1bbcad51-bc9e-4316-a591-67c975b99075 · POST 3532b9d8de|   受影响清单（新增 0 · 修改 0 · 删除 0 · 无需写入 0）:|   冲突/拒绝原因:|     ! 工作区文件已被手动修改，与基准和目标都不一致: a.txt||? 联动恢复被拒绝，未修改任何文件。|   可先执行 /switch 5c4c0ce3 仅切换对话。|
DEMO step=summary-switch node=c1917aff kind=branch_summary parent=c34721a7 summaryModelCalls=1 markerCount=1 targetViewMarkers=0 a.txt=C
```

读法：直接切换没有调用摘要模型、活动对话没有摘要标记、文件保持 `C`（仅对话切换不改磁盘）；冲突时预览直接拒绝，摘要询问回调一次都没被调用（`summaryPromptAsked=0`），文件仍是用户手改内容；带摘要切换只多了一次摘要请求，生成的是 `branch_summary` 节点、父节点是原目标 C，活动对话里恰好一份摘要，直接打开原目标 C 的视图里 0 份摘要，文件仍保持 `C`（摘要节点不改文件）。

## 六、自动化测试报告（真实执行结果）

执行环境：Windows 11、本机 Maven/JDK，全部使用假模型，无真实模型调用、无 Docker、无联网评测。工作区里同时存在其他未提交的任务改动（例如会话恢复加固相关文件），本次未还原它们；测试是在合并后的当前工作树上跑的。

执行命令（仓库根目录）：

```bash
mvn -pl simple-coding-agent -am test "-DskipTests=false" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dtest=*BranchSummary*Test,TreeCommandHandlerTest,SessionTreeProjectionTest,SessionTreeAcceptanceTest,SessionTreeWorkspaceIntegrationTest,*WorkspaceRestore*Test,*SessionResume*Test,AutoCompactionManagerTest"
git diff --check
```

实际执行结果（完整日志 `output/branch-summary/final-targeted-2.log`，同内容的首次运行在 `final-targeted-1.log`）：**62 项测试，0 失败，0 错误，0 跳过，BUILD SUCCESS**。

| 测试类 | 执行数 | 失败 | 错误 | 跳过 |
|---|---:|---:|---:|---:|
| `com.simplecli.cli.BranchSummarySwitchTest`（新增） | 10 | 0 | 0 | 0 |
| `com.simplecli.cli.TreeCommandHandlerTest` | 3 | 0 | 0 | 0 |
| `com.simplecli.history.SessionTreeProjectionTest` | 13 | 0 | 0 | 0 |
| `com.simplecli.history.SessionResumeTest` | 4 | 0 | 0 | 0 |
| `com.simplecli.agent.AgentSessionResumeTest` | 4 | 0 | 0 | 0 |
| `com.simplecli.memory.AutoCompactionManagerTest` | 8 | 0 | 0 | 0 |
| `com.simplecli.snapshot.SessionTreeAcceptanceTest` | 4 | 0 | 0 | 0 |
| `com.simplecli.snapshot.SessionTreeWorkspaceIntegrationTest` | 1 | 0 | 0 | 0 |
| `com.simplecli.snapshot.WorkspaceRestoreFailureTest` | 8 | 0 | 0 | 0 |
| `com.simplecli.snapshot.WorkspaceRestoreSafetyTest` | 7 | 0 | 0 | 0 |

`git diff --check` 没有空白错误，只有本机 Git 的 LF→CRLF 转换提示。

新增的 `BranchSummarySwitchTest` 覆盖内容（逐项对应任务文档第六节）：

- 兄弟分支只带离开分支 C 的消息（不含公共祖先 A、目标 B），顺序为时间顺序；同节点、祖先到后代不询问且零模型请求；旧四参 API 兼容；跨会话导入的旧根与当前节点无公共祖先时静默解释并跳过。
- 选 1/2/3、空回车默认 2、非法输入重问、输入结束/异常取消；文件确认与摘要意向独立（取消意向、拒绝文件确认都不调用摘要模型）；`--workspace` 冲突在询问摘要前整批拒绝。
- 摘要成功：检查点元数据、选中摘要节点、父节点为原目标、继承目标快照、原目标视图 0 摘要；后续真实请求只带 1 份摘要；重复切换不递归总结旧摘要；`/tree` 标签与详情。
- 重启重建：重新打开同一日志后节点、选中指针、投影一致，新 Agent 继续提问只带 1 份摘要。
- 失败回退：超时/空结果/工具调用响应/连续两次失败/取消，均不写检查点、不留下摘要节点；摘要节点 ID 已存在时拒绝写入且不追加事件；上下文容量不足时拒绝并允许改直接切换，不删除目标原文。
- 联动恢复：成功时文件与摘要同时可见、文件基准仍是原目标、`workspaceBaseline.nodeRef` 是原目标；摘要节点及其后代能正常参与后续文件恢复；生成摘要期间文件被外部修改时锁内复核拒绝，不留下摘要节点、不重试摘要；纯对话切到 B 后再联动切到 A 时，摘要材料来自选中分支 B，文件差异按文件基准 D→目标 A 计算。
- 摘要器单元：超长材料按完整轮次截断并保留最新轮次、拒绝截断输出/工具调用/空结果/IO 异常、成功时记录用量回调、线程中断按取消处理。

说明：测试编译时，工作区里原本存在一个未跟踪的 `simple-coding-agent/src/test/java/com/simplecli/cli/RecoveryCommandAcceptanceTest.java`，它引用了当时尚不可见的测试支持类而不能通过编译，属于其他未提交任务的文件；为了能跑点名测试，执行期间把它临时移到仓库外，内容未改，副本保存在 `output/branch-summary/aside-RecoveryCommandAcceptanceTest.java.txt`。同一时段仓库里出现了其他会话生成的恢复测试文件（`WorkspaceRecoveryHardeningTest` 等），它们不在本次改动范围内。

## 七、与 Pi 的差异

| 方面 | Pi | SimpleCLI 本次实现 |
|---|---|---|
| 存放方式 | 先写独立摘要条目，再把叶子移到摘要条目 | 摘要内容、目标引用、来源和最终视图都在同一条 `tree_switch` 检查点里，摘要节点由读取方派生；不存在两条记录之间的半完成状态 |
| 节点关系 | 摘要条目成为新的当前位置（类似替换叶子） | 摘要节点是原目标节点的子节点，原目标和原视图不变；摘要只在摘要节点及其后代里出现 |
| 消息形态 | 摘要作为分支摘要条目参与导航 | 追加一条带固定首行标记的 user 消息 + 一条固定确认 assistant 消息，恢复外部来源标记，保持工具调用/结果配对 |
| 选材与预算 | 消息级最近公共祖先 + 固定预算 | 按节点父链求最近公共祖先，只读节点原始消息区间；复用现有摘要序列化并按完整轮次截断；不给工具、不写历史 |
| 交互 | `skipPrompt` 配置项等 | 固定三态询问，无新配置开关；默认直接切换；只有选 1 才调用一次摘要模型 |
| 工作区 | 无 SimpleCLI 这套文件恢复流程 | 与原有预览/确认/锁/补偿/指纹复核绑定，锁外生成摘要，锁内复核后在最终检查点合入同一份摘要 |

## 八、未验证边界与遗留问题

- **真实模型效果未验证**：按照项目规则没有调用真实模型。假模型只能证明请求次数、请求内容范围、持久化、界面文案和错误处理正确；真实模型的摘要质量、是否真的节省上下文或费用没有测试，也不给出任何节省比例。
- **真实终端交互未手工验证**：三态询问使用模拟输入回调测试（含非法输入重问、EOF、异常）；真实 JLine 终端上的 `Ctrl+C` 与多字节输入只在代码路径上按取消处理，未做人工终端验证。
- **进行中请求的取消**：摘要器在调用前和调用后都会检查线程中断/取消上下文，并把 `CancellationException` 当作取消；但真实网络请求中途取消依赖 `LlmClient` 实现，未用真实供应商验证。
- **请求预算与真实 CLI 链路**：摘要请求使用 `Agent.getLlmClient()`，CLI 下该客户端由 `RootTaskLlmClient` 包装，理论上计入根任务请求预算；测试中使用的是假模型，没有对预算封装做端到端断言。
- **压缩节点取材跳过**：`BranchSummaries.collect` 中跳过压缩节点、`branch_summary` 和旧根的分支已有针对性测试（旧摘要不递归、旧根无公共祖先说明）；真实压缩节点作为离开分支时的取材跳过未单独写新测试，但压缩/清空历史的树重建与投影由 `SessionTreeProjectionTest` 的 13 项回归覆盖并通过。
- **进程崩溃与检查点异常**：摘要只在唯一检查点里提交，结构上不会出现“有摘要没检查点”的孤立节点；联动恢复写文件失败或复核失败不提交摘要已有测试覆盖。但没有在带摘要的联动恢复中注入“检查点写入异常/进程崩溃后再恢复”的故障，只沿用已有恢复测试（它们覆盖无摘要路径的补偿、待恢复记录和按 `operationId` 幂等收尾），将其视为本次未单独验证的边界。
- **平台**：只在 Windows 上进行；Linux/macOS 下的文件锁、符号链接等行为依赖原有恢复测试的既有结论，本次未跨平台执行。
- **跨会话**：通过 `/resume` 导入的另一个会话旧根与当前树没有公共祖先，会解释原因并跳过摘要；若以后引入跨会话父链或共享根，需要重新确认取材范围。
- 本功能只改了本地交互式 CLI 的 `/switch`；模型工具、Plan、Team、全屏、微信、后台任务的行为没有变化。
