# Simple CLI 冗余清理执行计划

2026-12-13 · layered-refactor · 审查基准 5f5d3ad · 供正在执行分层重构的 Agent 使用

## 先接着做阶段 5

**工作区补充**　最后核对时，阶段 5 正在把交互流程从 cli/Main.java 移到 cli/InteractiveCliSession.java。先完成这次迁移和验证，再做 B1。工作区中的 Plan 生产调用已移到 InteractiveCliSession.createPlanAgent 调用处（约 966 行），两个创建方法当时仍在 Main。启动页调用也随交互流程移动。以下旧行号对应提交版本，优先在这两个文件中按符号定位。不要复制一套新的会话类，也不要为迁移方便把全部私有方法改成公开方法。

请继续当前任务。阶段 4 已把 ReAct、Plan 单任务和 Team Worker 的执行循环迁入 AgentExecutionKernel。阶段 5 步骤 0 已补命令行取消测试。先完成手头的取消与执行服务迁移，在下一次改动会话创建代码时做 B1。不要为此中断当前提交或重新搬目录。

本计划是原八阶段计划的增补。执行前读取 AGENTS.md，查看 git status --short、git log -6 --oneline 和当前差异。若已有更新，按方法名查找，已经满足验收条件的工作只记录证据。保留其他人的改动，避免两个 Agent 同时编辑同一文件。以下源码路径相对于 simple-coding-agent/src/main/java/com/simplecli/，行号仅用于定位基准版本。

|顺序|安排|处理决定|完成证据|
|---|---|---|---|
|1|阶段 5，统一会话创建时|B1 合并 Plan、Team 创建逻辑，删除测试专用分支|实际入口与测试走同一构造代码|
|2|阶段 5，Main.java 改动稳定后|A1 直接删旧打印方法，迁移测试后清理旧提示数据|启动页测试覆盖实际输出|
|3|阶段 5，终端入口和降级路径已验证后|A2 有条件删除旧弹窗审批类，B2 合并文本审批交互|正常审批、拒绝及终端降级均有回归结果|
|4|阶段 6，修改工具注册前|B3 合并四处工具展示逻辑|一个工具标签来源，各界面保留独立布局|
|5|阶段 6，工具执行协议稳定后|B4 合并图片和工具消息构造，B5 评估计数与取消检查|三模式固定消息序列保持，预算及取消无新增失败|
|6|阶段 7，发布前|C1 清点旧路径，验证产物并更新架构说明|可复核的测试汇总、保留项及回退说明|

建议每项单独提交。A2 与 B2 可分开。若 A2 的兼容性无法确认，保留旧类并继续其余工作。若 B5 只减少一两行却改变异常次序，跳过并说明理由。

## A · 删除清单

### A1　可直接删除的私有方法

- [ ] 删除 cli/Main.java 中的 printStartupHints(PrintStream)，基准行 2962。全仓跟踪文件中只有定义。当前入口约在 380–384 行，分别走 inline.installStartupScreen 和 printStartupScreen。删除前再查未提交文件和反射字符串。
- [ ] 分开处理 startupHints()。旧打印方法删除后，仍有 MainInputNormalizationTest 调用它。先让测试断言真实启动页生成的内容，复用现有 startupBannerLines 或实际生成入口。检查普通和行内界面均未铺开 /model、/index、/skill 的详细用法。核对 Tab 补全提示实际出现的位置，若现状不同，记录差异并单独处理，不能为通过旧测试擅改文案。
- [ ] 确认没有生产或测试引用后，删除旧列表和只验证该列表的断言。保留启动画面、命令补全及 SlashCommandHint。运行测试组 S。

### A2　确认兼容性后删除的公开类

- [ ] 候选为 tui/hitl/TuiHitlHandler.java。当前生产和测试 Java 代码中只找到自身定义。tui/lanterna/TuiBootstrap.java 约 147 行安装 RendererHitlHandler，由 LanternaRenderer.promptApproval 显示审批框。
- [ ] 搜索类名、全限定名、服务注册、配置、反射、插件示例及对外 API 说明。历史设计稿和评测快照中提及类名不代表运行依赖，不改历史记录。若有外部调用或公开兼容承诺，保留兼容入口并记录调用者。
- [ ] 先覆盖弹窗同意、拒绝、关闭、切回普通终端。确认未使用旧类且实际路径可验证，再删文件并干净构建。新增失败就撤回该删除。无可用图形终端时，使用可控的模拟对话框，仍未验证的真实交互单列。
- [ ] 保留 TerminalHitlHandler。Main 在启动时使用它，且在终端界面初始化失败时会切回它。保留 SwitchableHitlHandler 的切换能力及 TuiBootstrap、TuiSessionController。

## B · 合并清单

### B1　共享 Agent 创建逻辑，优先处理测试与生产分离

**定位**　cli/Main.java 约 1081、1090、1443–1476 行，tui/lanterna/TuiSessionController.java 约 274–296 行，测试 MainPlanAgentFactoryTest。测试使用三参数 createPlanAgent，命令行实际使用另一重载。两处都手工传递同一批依赖，界面入口又组装一次。

1. [ ] 先给真实命令行和终端界面入口加测试，捕获实际选择的模型、工具注册表、记忆管理器、会话记录、输出流和计划审核回调。用内存输出流检查输出没有跑到全局 System.out。
2. [ ] 优先复用阶段 5 已有的会话或执行服务。在同一处创建 Plan 和 Team 对象。若尚无合适位置，可用两个简单创建方法。按会话共享资源，按任务创建运行状态，避免缓存上一次的模型、预算或取消令牌。
3. [ ] 命令行继续支持交互审核、修改和取消。TUI 当前传入自动执行回调，保留原行为并单独标注策略差异。禁止把自动执行回调当成所有入口的默认值。模式提示和输出目标仍由入口控制。
4. [ ] 让 MainPlanAgentFactoryTest 调用实际创建路径。验证 Plan 内部 Planner 也使用同一份会话记录。删除只服务于测试的重载与重复构造段。无界面、后台、微信入口按已有模式能力接入，避免扩大权限或新增模式。
5. [ ] 运行 S、E。切换模型后下一个任务使用新客户端。不同会话间无授权、历史、任务状态串用。取消后再次提交任务可正常运行。

### B2　合并文本审批交互，保留权限边界

- [ ] 比较 hitl/TerminalHitlHandler.java 的 promptUntilDecision、promptApproveAllScope、promptModifiedArguments 与 render/PlainRenderer.java 的 promptApproval 及同名辅助方法。先用同一组输入记录两条路径的输出、结果及授权范围。
- [ ] 只提取共同的文本选项解析、参数编辑和读写交互，显式传入输入与输出。审批策略、开关、同步锁及本会话授权缓存继续由原处理器负责。不同界面只共享一致的规则。不要增加全局缓存或额外读取同一输入流。
- [ ] 覆盖单次允许、拒绝、按工具或 MCP 服务授权、清空授权、修改参数、非法 JSON、空输入、输入结束、异常、并发提示和界面降级。不能因异常自动放行，也不能将单次允许扩大为长期授权。检查修改后的参数仍经过原校验。
- [ ] 运行 H。任何权限范围扩大、提示交错或审批结果变化，撤回该次替换并保留失败用例。

### B3　四处工具展示共用格式化规则

|位置|共享部分|必须保留|
|---|---|---|
|agent/PlanExecuteAgent.java 1156 附近|分组、名称、参数摘要|任务输出流、可见工具过滤|
|agent/SubAgent.java 624 附近|同上|Worker 输出流、可见工具过滤|
|render/PlainRenderer.java 59、257 附近|同上|普通终端逐行输出|
|render/inline/ToolCallRenderer.java 101、148 附近|相同的名称、参数摘要规则|单行摘要、折叠、展开及界面宽度处理|

1. [ ] 用同一批调用记录各界面可见输出。先对比名称表、MCP 标签、参数取值和空值处理，再提取共同部分。保留场景特有的展示差异。
2. [ ] 在应用的 render 包内复用已有格式化代码或提取一个无状态工具类。先迁普通界面，再迁 Plan、Worker，最后接入行内界面。不让 simple-tui 为此反向依赖模型协议、具体工具或应用层。
3. [ ] 保持首次出现的分组顺序、组内次序和次数。只接收已过滤的展示数据，隐藏工具不得出现在名称、数量或参数中。不要用展示数据替换真实执行列表或计数来源。
4. [ ] 验证空列表、未知工具、同名工具交错、MCP 名称异常、空参数、无效 JSON、中文、换行、长度 79/80/81、超长命令和敏感字段。若现有回退分支会展示敏感参数，记录为单独缺陷，用虚构值补测试后修复。
5. [ ] 删除已迁移的 toolLabel、formatMcpLabel、extractKeyParam 及重复打印主体。仅移除确实不再使用的导入或字段。运行 R、L。新增一种工具的公共标签应只改一个地方。

### B4　统一工具消息构造，保留各模式的验收顺序

**定位**　agent/Agent.java 451、1192 附近，agent/PlanExecuteAgent.java 977、1129 附近，agent/SubAgent.java 约 410、602 行。按 afterToolExecution 和 appendImageToolMessages 查找。

|模式|当前观察数据的时点|迁移后要保持的结果|
|---|---|---|
|ReAct|技能消息准备后，验收读取处理后的结果|部分结果、状态更新与会话记录一致|
|Plan 单任务|技能消息准备前，验收与工具批次事件读取原始结果|任务 ID、结果顺序、原始内容指纹和验收一致|
|Team Worker|技能消息准备后，可选观察器读取处理后的结果|无观察器也可运行，角色名与各自消息互不串用|

- [ ] 第一步只抽取图片消息构造。没有图片就跳过，有图片则保留原提示文字、图片顺序与数据边界。提示中关于图片内指令不可执行的说明不得丢失。由各模式写入各自的历史记录和来源字段。
- [ ] 第二步再共享工具文本消息构造。保留 ToolResultBoundary.wrap、原始调用 ID、失败及超时结果。按原顺序先写本批全部工具文本，再写图片、可选技能消息，最后写停滞提醒。避免同一条消息写入两次。
- [ ] 只共享已经一致的逻辑。保留各模式的验收、事件、部分结果汇总和提醒展示。不要让执行内核直接依赖 SkillRegistry、会话存储、终端或具体工具。若抽取后要传入大量回调，就停在纯消息构造这一步。
- [ ] 运行 L。补充混合文本与多图、部分拒绝、失败与超时、技能已加载、重复提醒、并行工具乱序完成、取消后读取部分结果。核对发给模型的下一轮消息以及会话记录中的模式、来源、角色和调用 ID。

### B5　谨慎简化预算记录与取消检查，独立于 B4

- [ ] agent/Agent.java、PlanExecuteAgent.java、SubAgent.java 各自调用 budget.recordToolCalls。先检查当前所有 LoopBody 实现和测试替身。若三者都要按模型返回的原始工具批次记录一次，可迁到 AgentExecutionKernel.runLoop 的工具分支并同步删去旧调用。确认日志、渲染或回调抛错时是否应计数。无法保持语义时继续留在模式内。
- [ ] 区分工具批次记录、模型请求总预算、Token 用量。一次模型响应含三个工具，工具记录接收一个包含三项的批次。不得按三个模型请求计费，也不能只记录审批放行的工具。取消后已产生的 Token 仍按原规则统计。
- [ ] runLoop 和 admitIteration 都会读取消令牌，前者还检查线程中断。TaskUnderstandingEngine 直接调用 admitIteration。优先保留这两处低成本检查。若合并，需验证独立调用者和线程中断语义，不能删掉请求前后或异常路径的取消检查。
- [ ] 保留 AgentBudget 的局部预算、RunawayGuard 的行为提醒、RootTaskScope 的任务总预算与 TaskAcceptance 的验收。提醒器的状态应按原作用域隔离，避免两个 Worker 相互触发提醒。
- [ ] 运行 E、L。新增边界包括已取消、仅线程中断、准备工具时取消、请求在途取消、响应返回后取消、无工具响应、最后一次预算、超限前拦截、多个 Worker 共享预算。核对请求次数、终止原因、部分结果和令牌清理。

## C1 · 阶段 7 清点与发布前验收

1. [ ] 在最终分支重新搜索旧方法、旧类、反射字符串和测试专用入口。检查新代码没有再次复制工具标签表或图片提示。保留历史评测材料。同步 docs/architecture/ARCHITECTURE.md 中实际生效的职责和依赖。
2. [ ] 维持现有模块方向。若 simple-agent-core 尚未独立，按当前包落地。评测模块的迁移遵循原计划与仓库授权，本清理任务不改评分、评测数据或运行规则。
3. [ ] 选择不影响其他 Agent 的独立构建目录或隔离副本做干净构建。确认构建使用的源码包含待验收改动。检查原启动脚本及 target/simplecli-1.0-SNAPSHOT.jar，确认旧类没有因增量编译残留。验证普通、行内和全屏界面启动与降级。
4. [ ] 每项单独记录提交、实际测试数、失败与跳过、行为差异和回退方式。新增失败先定位，影响权限、重复执行、数据丢失或跨会话污染时暂停该项切换。只撤回本项改动，保留失败用例及其他人的工作。

## 离线验证命令

在仓库根目录用 PowerShell 执行。改动前后用同一环境、同一组测试。先核对最新测试类名，再选对应组。若新增用例在新类中，追加到该组。以下是建议执行的命令，本计划编写时没有运行这些测试。

~~~powershell
git status --short
git log -6 --oneline
rg -n 'printStartupHints|startupHints\(|TuiHitlHandler|createPlanAgent\(' simple-coding-agent/src
git grep -n TuiHitlHandler
$groups = @{
  S = 'MainInputNormalizationTest,MainPlanAgentFactoryTest,MainRunModeTest,AgentConversationLedgerTest'
  E = 'MainCancelSupportTest,HeadlessTaskOutcomeTest,HeadlessRequestBudgetTest,RootModeOutcomeTest,TeamCancellationTest'
  H = 'TerminalHitlHandlerTest,RendererHitlHandlerTest,SwitchableHitlHandlerTest,HitlToolRegistryTest,TuiBootstrapTest,LanternaRendererTest,InlineApprovalPrompterTest,PlainRendererTest'
  R = 'PlainRendererTest,ToolCallRendererTest,InlineRendererTest,AgentStreamRendererTest'
  L = 'ReactMessageSequenceTest,PlanTaskMessageSequenceTest,WorkerMessageSequenceTest,AgentExecutionKernelTest,AgentBudgetTest,AgentBudgetFinalizationTest,AgentRunawayReminderTest,RunawayGuardTest,AgentConversationLedgerTest'
}
# 示例为 B1。其他任务按正文替换组名。
foreach ($group in @('S','E')) {
  mvn -pl simple-coding-agent -am test '-DskipTests=false' "-Dtest=$($groups[$group])" '-Dsurefire.failIfNoSpecifiedTests=false'
  if ($LASTEXITCODE -ne 0) { throw "测试组 $group 失败，请保存报告并排查" }
}
~~~

- -am 会连同依赖模块一起构建。允许上游模块无匹配测试后，必须逐项核对应用模块本次生成的 target/surefire-reports，避免测试名拼错导致零测试也通过。保留改动前后的报告，排除旧报告。
- 基准提交说明提及 RootModeOutcomeTest 有 4 个 TUI 环境错误。先复现并对照异常、用例名和环境，未复现时按实记录。禁止把所有 TUI 失败直接归为环境问题。S、H 等组的通过也不能替代真实入口验证。
- 阶段结束按仓库约定执行允许的离线回归。隔离环境执行 mvn clean package 检查构建，默认跳过测试，单独记录测试结论。此任务不调用真实模型、不启动 Docker、不启动正式评测。

## 交付给项目负责人的汇总格式

|任务|实际删除或合并的代码|保留内容及理由|测试通过 / 失败 / 跳过|尚未验证的场景|提交与回退方式|
|---|---|---|---|---|---|
|按任务编号逐行填写|注明文件和方法|注明调用者或语义差异|注明基线与本次结果|写清阻塞原因|注明可单独撤回的提交|

验收重点是修改一次规则即可覆盖所有相关入口、不同模式仍保留原有行为、测试能跟随实际生产路径。无需为减少行数强行合并不同语义的代码。
