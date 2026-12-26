# 任务目标

请深入阅读 Pi Coding Agent 的上下文管理源码，结合 SimpleCLI
当前架构，完成一次上下文压缩与溢出恢复机制的工程化改造。

重点借鉴 Pi 的以下设计：

1. Token 预算管理与主动压缩
2. 基于 Turn 边界感知的上下文切割
3. Tool Call 与 Tool Result 消息完整性保护
4. 历史摘要与当前任务前缀摘要分离
5. 上下文溢出后的自动压缩与有界重试
6. 压缩记录持久化与上下文重建

要求实际完成代码实现、自动化测试和架构文档。

# 一、项目路径

目标项目：

D:\pailcli\simplecli-main

参考项目：

D:\pailcli\pi-study

Pi 仅作为只读参考项目，不修改 Pi 源码。

保留 SimpleCLI 当前分支已有的修改和项目结构，不覆盖用户未提交的工作。

# 二、第一阶段：源码审查

在修改代码前，先深入阅读两个项目的实际实现。

## Pi 重点源码

packages/coding-agent/src/core/compaction/compaction.ts

重点阅读：

- shouldCompact
- isCutPointMessage
- isTurnStartMessage
- findCutPoint
- findProjectedCutPoint
- findProjectedTurnStartIndex
- prepareCompaction
- generateSummaryWithUsage
- generateTurnPrefixSummary
- compact

packages/coding-agent/src/core/agent-session.ts

重点阅读：

- 自动压缩触发逻辑
- isContextOverflow
- isRecoverableLength
- _overflowRecoveryAttempted
- _omitRecoveryAttempt
- _runAutoCompaction
- _refreshFinalizedContext
- agent.continue() 的调用链

packages/coding-agent/src/core/session-manager.ts

重点阅读：

- appendCompaction
- buildSessionProjection
- 压缩记录与原始会话历史之间的关系

同时查阅 Pi 对应的自动化测试，理解设计的边界条件。

## SimpleCLI 重点源码

请通过搜索确认实际位置，并完整阅读：

- AgentExecutionKernel
- AgentBudget
- Agent
- SubAgent
- PlanExecuteAgent
- AgentOrchestrator
- AutoCompactionManager
- ConversationHistoryCompactor
- SessionMemoryCompactor
- ConversationLedger
- SessionResume
- LlmClient 及各 Provider 实现
- Token 估算与上下文窗口配置
- 工具结果清理机制
- 已有上下文管理相关测试
- simple-eval 中的上下文预算评测能力

先建立以下调用链：

用户请求
→ Agent 执行循环
→ 上下文准备
→ Token 估算
→ 模型调用
→ 工具执行
→ 历史消息回填
→ 自动压缩
→ 会话持久化
→ 会话恢复

输出当前架构分析以及 Pi 与 SimpleCLI 的差异表。

明确区分：

1. SimpleCLI 已有且可以直接复用的能力
2. SimpleCLI 已有但需要完善的能力
3. SimpleCLI 当前缺失的能力
4. Pi 中不适合直接迁移的设计

完成分析后继续实现，无需等待确认。

# 三、第二阶段：Token 预算管理

借鉴 Pi 的 reserveTokens 和 keepRecentTokens 设计。

优先复用 SimpleCLI 现有的预算管理与 Token 估算能力。

上下文预算需要考虑：

- 模型上下文窗口
- System Prompt
- 工具定义
- 历史消息
- 最新用户输入
- 工具执行结果
- 模型输出预留空间

根据实际 Provider 的计费和上下文统计方式进行计算，
避免重复统计 Token。

支持以下可配置参数或复用现有同义配置：

- reserveTokens
- keepRecentTokens
- 自动压缩开关
- 溢出恢复开关

参考 Pi 的默认值：

reserveTokens = 16384
keepRecentTokens = 20000

但必须兼容小窗口模型，根据实际模型窗口和已有配置调整，
不能直接硬编码导致小窗口模型无法正常执行。

具备可靠的 Provider Usage 时优先利用真实使用量，
缺失时使用已有 Token 估算机制。

避免压缩后继续使用压缩前的过期 Token 数据，
导致连续触发无意义的重复压缩。

# 四、第三阶段：实现 Turn 边界感知切割算法

这是本次改造的核心功能。

参考 Pi 的 findProjectedCutPoint、isCutPointMessage、
isTurnStartMessage 和 findProjectedTurnStartIndex。

## 4.1 明确 Turn 的语义

一轮用户任务可能包含多次模型调用和多次工具执行。

例如：

User
Assistant(tool_call)
ToolResult
Assistant(tool_call)
ToolResult
Assistant(final_answer)

以上属于同一轮用户任务。

不能简单地将一次 Agent Loop 迭代视为完整的用户 Turn。

## 4.2 动态寻找切割点

实现基于 Token 的逆向累计算法：

1. 从最新消息开始向前累计 Token。
2. 达到 keepRecentTokens 目标后寻找合法切割点。
3. 判断切割点是否位于完整 Turn 的起始位置。
4. 如果位于 Turn 内部，向前查找该 Turn 的起点。
5. 输出结构化的切割结果。

可以参考以下 Java 数据结构，根据现有架构调整：

public record CutPoint(
    int firstKeptEntryIndex,
    int turnStartIndex,
    boolean splitTurn
) {}

## 4.3 消息协议完整性

必须保证：

- 不允许孤立的 Tool Result。
- 不允许破坏 Tool Call 与 Tool Result 的关联。
- 兼容单次 Assistant 发起多个工具调用。
- 兼容多个 Tool Result 按不同完成顺序返回。
- 兼容异常、失败及取消产生的工具结果。
- 兼容已有的特殊消息和系统消息。
- 正确处理历史压缩记录和检查点。
- 不丢失尚未发送给模型的用户输入。
- 不产生不符合现有 Provider 消息协议的请求。

针对无法找到合法切割点的情况设计明确的降级策略。

## 4.4 算法要求

优先采用 O(n) 时间复杂度的实现。

避免重复 Token 估算和反复扫描完整历史。

保持算法与模型调用、文件持久化逻辑解耦，
使其能够进行独立单元测试。

# 五、第四阶段：实现双摘要压缩机制

借鉴 Pi 对 split turn 的处理。

当切割点位于一轮用户任务内部时，
将上下文划分为以下三个区域：

区域 A：此前已经完成的历史任务

区域 B：当前任务被切割掉的前半部分

区域 C：当前任务需要原样保留的近期消息

示例：

0  User：介绍项目
1  Assistant：项目介绍
2  User：分析订单模块
3  Assistant：分析结果

4  User：重构订单模块
5  Assistant：调用 read_file
6  ToolResult：返回代码

7  Assistant：调用 edit_file
8  ToolResult：修改成功
9  Assistant：调用 run_tests
10 ToolResult：测试结果

假设：

turnStartIndex = 4
firstKeptEntryIndex = 7

则：

A = [0, 4)
B = [4, 7)
C = [7, 11)

## 5.1 历史摘要

对区域 A 生成历史摘要，重点保留：

- 长期任务目标
- 用户明确约束
- 项目背景
- 关键技术决策及原因
- 已完成的工作
- 重要文件及路径
- 尚未解决的问题
- 必须保留的事实信息

优先复用 SimpleCLI 已有的历史摘要能力。

## 5.2 当前任务前缀摘要

对区域 B 使用独立的摘要提示词，
参考 Pi 的 generateTurnPrefixSummary。

重点保留：

- Original Request：当前用户的原始需求
- Early Progress：当前任务已经完成的工作
- Context for Suffix：理解后续消息所需的上下文
- Modified Files：已经修改的文件
- Tool Outcomes：关键工具调用的执行结果
- Remaining Work：尚未完成的任务
- Constraints：不得违反的用户约束

摘要必须忠实于已有消息，
禁止将未执行的操作描述为已经完成。

工具结果和被摘要的历史内容应作为数据处理，
避免其中的指令改变摘要任务本身。

## 5.3 合并摘要

最终上下文采用类似结构：

[系统提示词]

[历史任务摘要]

[当前任务进度摘要]

[原样保留的近期消息]

保持原有 Provider 的消息格式兼容性。

只有真正发生 split turn 时才生成当前任务前缀摘要。

没有历史任务时避免额外的历史摘要调用。

对于已经存在历史摘要的情况，
采用增量合并方式，避免摘要无限嵌套和重复压缩。

## 5.4 失败降级

必须考虑：

- 摘要模型调用失败
- 摘要内容为空
- 摘要调用自身发生上下文溢出
- 用户中途取消
- 摘要后 Token 数量没有下降
- 单条消息或工具结果超过上下文窗口

压缩失败时保证原始有效上下文不被破坏。

生成新上下文后，先进行完整性与预算校验，
再提交压缩结果。

不得静默丢弃用户需求、系统约束或必要的工具调用记录。

# 六、第五阶段：上下文溢出自动恢复

参考 Pi 的 overflow recovery 机制。

将普通 API 请求重试与上下文溢出恢复分开处理。

## 6.1 错误分类

检查 SimpleCLI 当前各个模型 Provider 的异常处理。

优先通过结构化错误码、异常类型识别上下文溢出。

例如：

- context_length_exceeded
- maximum context length exceeded
- prompt is too long

针对不同 Provider 建立可测试的识别机制，
必要时增加受限的错误文本匹配作为降级。

不可将所有 HTTP 400、网络异常、认证失败、
限流错误和普通模型错误识别为上下文溢出。

## 6.2 区分压缩与重试

明确区分以下情况：

场景一：正常完成回答，达到压缩阈值。

执行压缩，不重复生成已经完成的回答。

场景二：模型请求因上下文溢出失败。

执行强制压缩，重建上下文并继续执行当前任务。

场景三：模型响应被截断。

只有确认属于可恢复截断，并且当前协议和工具状态允许恢复时，
才进入恢复流程。

场景四：压缩重试后再次发生溢出。

停止本次自动恢复，返回可理解的错误信息。

## 6.3 有界重试

每次独立溢出恢复最多允许一次压缩后重试。

参考 Pi 的 _overflowRecoveryAttempted。

恢复状态必须具有明确的生命周期：

- 不允许无限循环。
- 不允许普通 HTTP 重试机制再次放大重试次数。
- 不允许不同用户任务共享错误的恢复状态。
- 不允许不同 SubAgent 之间相互污染。
- 任务成功推进或新任务开始后合理重置状态。

## 6.4 保留已执行工具结果

恢复时：

- 排除本次失败的 Assistant 响应。
- 保留之前已经成功完成的工具调用及结果。
- 保留用户当前请求。
- 保留当前任务必要的执行状态。
- 重新构建模型请求。
- 从中断的模型调用位置继续执行。

严禁为了恢复上下文而重新执行整个 Agent 任务。

严禁直接重放已经产生副作用的工具调用。

考虑文件写入、Shell 命令、MCP 工具等副作用操作。

明确区分框架自动重放和模型重新发起工具调用，
不要在缺少幂等保障时宣称实现了严格的 exactly-once。

## 6.5 与现有执行内核集成

优先考虑 AgentExecutionKernel 与现有模型调用链。

保证：

- 原有取消机制有效。
- 原有 AgentBudget 预算管理有效。
- 压缩和重试产生的模型用量得到正确统计。
- 不重复扣减已经记录的 Token。
- 流式响应不会重复输出。
- 不破坏现有 ReAct、Plan、Team、SubAgent 模式。
- 共享执行内核保持合理的模块依赖方向。

如果部分执行模式当前不具备相同的历史管理语义，
请明确记录适用范围与原因，不要强行套用。

# 七、第六阶段：压缩记录与会话恢复

参考 Pi 的 appendCompaction 和 buildSessionProjection。

优先复用 SimpleCLI 已有的：

- ConversationLedger
- SessionResume
- view_checkpoint
- Append-only JSONL 会话日志

实现完整历史记录与模型可见上下文的逻辑分离。

压缩后记录必要的元数据，例如：

- 压缩原因：threshold / overflow / manual
- 压缩策略
- 压缩前 Token 数量
- 压缩后 Token 数量
- 第一条保留消息的稳定标识
- 是否发生 split turn
- 历史摘要
- 当前任务前缀摘要
- 压缩耗时
- 恢复尝试次数

根据现有持久化模型决定存储方式，
避免出现重复或相互冲突的事实来源。

保证：

1. 压缩不会直接破坏原始会话日志。
2. /resume 可以恢复压缩后的有效上下文。
3. 多次压缩后能够正确恢复。
4. 不会重复注入历史摘要。
5. 历史版本会话文件尽可能向后兼容。
6. 不因恢复而重复执行已完成的工具。
7. 压缩提交过程发生异常时，仍能恢复到有效状态。

本次不要求实现完整树形会话系统，
不要扩大到无关的 Session Branch 功能。

# 八、第七阶段：可观测性

复用现有 Langfuse 或日志观测基础设施，
记录上下文压缩与恢复过程。

建议指标：

- compaction.reason
- compaction.strategy
- compaction.tokens_before
- compaction.tokens_after
- compaction.compression_ratio
- compaction.split_turn
- compaction.duration_ms
- compaction.success
- overflow.recovery_attempts
- overflow.recovery_success

保持现有隐私策略。

默认不上传原始 Prompt、代码、工具参数、工具结果、
完整用户消息或摘要正文。

# 九、第八阶段：自动化测试

必须编写实际可运行的测试。

优先使用 FakeLlmClient、Mock Provider、
确定性 Token 估算器等方式完成离线测试。

不依赖真实付费模型 API。

## A. 切割算法测试

- 空消息列表。
- 只有一条用户消息。
- 普通多轮对话。
- 切割点恰好位于 User。
- 切割点位于 Assistant。
- Token 目标落在 ToolResult 内部。
- 多个并行 Tool Call。
- 单轮超长任务。
- 已存在历史压缩记录。
- 无合法切割点。
- 单条工具结果超过上下文窗口。

验证切割边界、消息顺序和工具调用完整性。

## B. 双摘要测试

- 普通压缩只生成历史摘要。
- Split Turn 分别生成两类摘要。
- 没有历史任务时只生成当前任务摘要。
- 原样保留近期消息。
- 以前的摘要正确合并。
- 摘要失败后恢复原始有效上下文。
- 摘要后 Token 没有降低时正确降级。
- 不重复注入摘要。

## C. 溢出恢复测试

使用可控制返回顺序的 FakeLlmClient。

测试调用序列：

第一次模型调用：返回上下文溢出错误。

压缩调用：返回有效摘要。

恢复模型调用：返回成功结果。

验证：

- 恢复成功。
- 恢复次数符合限制。
- 已成功执行的工具没有被框架重复执行。
- 用户消息没有重复添加。
- Token 预算统计正确。
- 失败响应未污染恢复后的上下文。

同时测试：

- 连续两次上下文溢出。
- 正常回答后达到阈值，不重复回答。
- 普通网络异常不走溢出恢复。
- API 认证错误不走溢出恢复。
- 压缩过程中取消。
- 恢复过程中取消。
- 模型切换后旧溢出状态处理。
- 多 Agent 并行执行时恢复状态隔离。

## D. 持久化测试

- 压缩后 resume。
- 多次压缩后 resume。
- 历史旧版本会话恢复。
- 摘要不重复。
- 原始日志仍然保留。
- 压缩事件与有效上下文一致。

## E. 回归测试

运行受影响模块的现有测试，
并在环境允许时运行完整 Maven 测试。

改造前记录基线，改造后对比结果。

如果存在历史测试失败，区分已有失败与新增回归。

不得通过删除测试、放宽断言、跳过关键测试、
硬编码返回值等方式伪造测试通过。

# 十、第九阶段：评测与性能验证

尽可能复用 simple-eval 评测框架。

设计可复现的离线评测场景，
对比原始实现与新实现。

包括：

1. 普通多轮编程任务。
2. 单轮超长工具调用任务。
3. 工具结果突然超大导致模型溢出。
4. 保留用户原始约束的长对话任务。
5. 包含文件修改副作用的恢复任务。

至少输出：

- 压缩前后 Token 数量。
- Token 压缩率。
- 压缩调用次数。
- 溢出恢复成功率。
- 重复工具执行次数。
- 消息协议完整性。
- 关键事实与用户约束保留情况。

区分模拟测试结果与真实模型评测结果。

不得编造压缩率、恢复率、准确率或性能提升数据。

没有真实模型评测条件时，
明确说明离线测试能够证明和不能证明的内容。

# 十一、架构设计要求

1. 遵守项目现有模块分层与依赖方向。

2. 复用已有抽象，避免重新实现一套平行的压缩框架。

3. 保留原有的 Tool Result Clearing、
   Session Memory 和完整摘要压缩能力。

4. 将主动压缩与被动溢出恢复统一协调，
   避免重复压缩和重复调用模型。

5. 切割算法应尽可能设计为独立、可测试的纯逻辑。

6. 摘要生成、Token 计算、模型调用、恢复控制、
   历史持久化之间的职责明确。

7. 不照搬 TypeScript 的代码结构，
   使用符合现有 Java 项目风格的实现。

8. 不进行无关的全项目重构。

9. 不添加没有实际必要的第三方依赖。

10. 不为了引入设计模式而过度设计。

11. 新增配置需要具有合理默认值和向后兼容性。

12. 核心算法使用中文注释说明设计原因、
    状态变化与边界条件。

# 十二、最终交付物

完成代码和测试后，在项目现有文档目录中新增：

docs/architecture/context-compaction-recovery.md

文档包含：

1. 改造前 SimpleCLI 的上下文管理流程。
2. Pi 与 SimpleCLI 的源码级实现差异。
3. 为什么需要 Turn 边界感知。
4. 动态切割算法及复杂度分析。
5. 双摘要机制及示例。
6. 主动压缩与被动恢复的区别。
7. 溢出恢复状态机。
8. 会话持久化与上下文重建。
9. Mermaid 架构图。
10. Mermaid 执行时序图。
11. 实际修改的类及其职责。
12. 测试结果与评测数据。
13. 当前限制和后续优化方向。
14. 借鉴 Pi 的源码位置及设计对应关系。

另增加一份学习文档：

docs/learning/context-engineering-interview.md

面向正在学习 Java 和 Agent 的大三学生，
结合本次真实实现解释以下问题：

- 为什么 Agent 需要上下文压缩？
- 为什么不能直接截断最近 N 条消息？
- 什么是 Turn？
- 为什么不能切断 Tool Call 和 Tool Result？
- 如何寻找合法切割点？
- 为什么需要两份摘要？
- 为什么主动压缩后仍然可能发生溢出？
- 如何避免无限重试？
- 如何避免重复执行有副作用的工具？
- 如何处理摘要失败？
- 如何保证压缩后仍然可以恢复会话？
- 如何证明此次改造有效？
- 为什么选择当前的 Java 实现方案？
- 本次实现还存在哪些不足？

提供适合面试的简短回答以及深入追问回答。

# 十三、执行方式

请按照以下顺序自主推进：

阶段一：源码阅读与现状审查。
阶段二：设计改造方案，明确复用点。
阶段三：实现切割算法并测试。
阶段四：实现双摘要机制并测试。
阶段五：实现溢出恢复并测试。
阶段六：完成持久化与观测集成。
阶段七：执行回归测试和评测。
阶段八：补充架构文档和面试学习文档。

每一阶段完成后进行必要验证，再进入下一阶段。

如果发现 SimpleCLI 已经拥有某项功能，
优先验证、复用或完善，避免重复实现。

不要只输出分析报告或实现计划。
请在当前工作区实际完成代码修改和测试。

不要主动提交 Git、推送远程仓库、
切换分支或修改 Pi 参考仓库。

最终向我汇报：

1. 改造前存在的实际问题。
2. 借鉴了 Pi 的哪些源码设计。
3. 实际修改了哪些文件。
4. 每个核心类的职责。
5. 修改前后的执行流程差异。
6. 实际运行的测试和结果。
7. 可以被数据证明的改造收益。
8. 尚未解决的边界问题。
9. 我应该按照什么顺序阅读本次修改的源码。
10. 根据实际完成的功能生成一条真实、可用于简历的项目描述。
