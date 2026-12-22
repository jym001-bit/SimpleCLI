# 上下文压缩与溢出恢复机制改造说明

这份文档说明 `D:\pailcli\simplecli-main` 里上下文压缩和溢出恢复改造的设计、代码位置、验证结果和边界。参考项目是同机的只读项目 `D:\pailcli\pi-study`（Pi Coding Agent），本次没有修改 Pi 的任何源码。

> 阅读提示：
> - “上下文（context）”指下一次请求实际要发给模型的全部内容：system prompt、工具定义、历史消息、最新用户输入和工具结果。
> - “压缩（compaction）”指在不改变当前任务目标的前提下，把较早的对话换成摘要或更短的占位说明。
> - “Turn”在本文里指用户发起的一次完整任务，它可以包含很多次“模型调用 → 工具调用 → 工具结果 → 再调用模型”，最后以模型的普通回答结束。
> - “主动压缩”是还没出错时按占用阈值提前做；“被动恢复”是模型已经报上下文超长或被长度截断后才做。
> - 文中所有离线评测数字都来自 `FakeLlmClient`（假模型客户端，不联网、不花钱、不调用真实供应商）和确定性 Token 估算，不是真实模型评测结果。

---

## 1. 改造前 SimpleCLI 的上下文管理流程

改造前主流程大致如下：

```text
用户输入
  → Agent.run / AgentExecutionKernel 循环
  → prepareIteration 阶段调用 AutoCompactionManager
      → 超大工具结果由 ToolResultOffloader 落盘（>32000 字符）
      → 旧工具结果由 ToolResultClearer 按阈值替换正文
      → 若仍超过摘要阈值，先试实验性的 SessionMemoryCompactor
      → 失败或关闭时回退 ConversationHistoryCompactor 完整摘要
  → 上下文写入 conversationHistory
  → 调 LlmClient.chat
      → 普通 HTTP/网络/业务异常直接向上抛
  → 执行工具、把结果追加回 conversationHistory
  → 把消息追加到 append-only 的 ConversationLedger JSONL
  → /resume 用 SessionResume 重放记录并还原 ReAct 对话
```

改造前存在的实际问题：

1. **阈值公式写死**：主要用 `window - min(20k, window/4) - min(13k, window/8)`，没有可配置的 `reserveTokens` 和 `keepRecentTokens`，小窗口模型也没有自动收紧保留区。
2. **按“最近 N 个用户轮次”切分，不是按 Token 切分**：旧 `ConversationHistoryCompactor(llmClient, retainRecentRounds)` 默认保留最近 3 个 user 轮次。历史很长时可能保留过多；一轮特别长时也可能切不开。
3. **不能处理轮次内部切分**：旧算法只在 user 消息处切开，没有“当前任务前半段摘要 + 后半段原样保留”的双摘要能力。
4. **Token 估算和真实用量脱节**：只有字符串估算，没有把供应商返回的 `prompt_tokens + completion_tokens` 当作锚点；压缩或清理后也没有统一让旧用量失效，容易出现“压缩完了还按旧用量连续触发”或“真实已经快满，估算却觉得没满”。
5. **没有被动溢出恢复**：模型返回 `maximum context length exceeded` 或响应被 `finish_reason=length` 截断时，没有“强制压缩一次、再重试同一个请求”的路径；常见结果是整轮直接失败，或者由上层错误处理成通用异常。
6. **错误分类不细**：没有区分上下文溢出、网络失败、鉴权失败、限流和服务端错误；不能把所有 HTTP 400 都当成溢出，否则会误压缩。
7. **摘要结果缺少严格提交前校验**：旧逻辑没有统一的“双摘要结构校验 + 工具调用/结果协议校验 + 压缩后 Token 必须下降 + 取消检查 + 失败回滚”。
8. **压缩记录字段不够完整**：会话记录里已有 `view_checkpoint` 和压缩事件，但缺少统一的 reason、strategy、splitTurn、firstKeptMessageId、两类摘要、耗时、恢复尝试次数等字段，难以做 `/resume` 后的精确还原和观测。
9. **可观测指标不统一**：没有统一的 `compaction.reason/strategy/tokens_before/tokens_after/compression_ratio/split_turn/duration_ms/success` 和 `overflow.recovery_attempts/overflow.recovery_success`。
10. **测试覆盖面不足**：缺少切割算法的边界测试、双摘要和失败降级测试、溢出重试有界性测试、并行 Agent 隔离测试、多次压缩后 `/resume` 测试，以及不调用真实模型的离线评测。

同时也要说清楚：**ToolResultOffloader、ToolResultClearer、Session Memory、ConversationLedger、view_checkpoint、SessionResume 这些能力本来就有，本次是复用和补齐，没有另起一套平行框架。**

---

## 2. Pi 与 SimpleCLI 的源码级实现差异

### 2.1 对应关系总表

| 能力 | Pi Coding Agent（只读参考） | 改造前 SimpleCLI | 改造后 SimpleCLI |
|---|---|---|---|
| 预算设置 | `packages/coding-agent/src/core/compaction/compaction.ts:120-130` 的 `CompactionSettings`，默认 `reserveTokens=16384`、`keepRecentTokens=20000`；`shouldCompact()` 在 `267-270` 行判断 `contextTokens > contextWindow - reserveTokens` | `ContextProfile` 固定公式，没有两个可配参数 | 新增 `context/CompactionSettings.java`，支持配置并兼容旧窗口阈值：先算旧公式的 conservative floor，再和按窗口收紧后的 reserve 取较大值 |
| 切割点 | `compaction.ts:353` `isCutPointMessage`、`368` `isTurnStartMessage`、`448` `findCutPoint`、`791` `findProjectedCutPoint`；在 session entry 的 projection 上切 | `ConversationHistoryCompactor` 按真实 user 消息下标找“最近 N 轮” | 新增 `TurnCutPointFinder` 和 `CompactionMessages`，直接在 `List<LlmClient.Message>` 上做 Token 逆向累计和轮次边界判断 |
| 双摘要 | `prepareCompaction`（`861` 行附近）、`generateSummaryWithUsage`（`698` 行附近）、`generateTurnPrefixSummary`（`1064` 行） | 只有一份四栏目历史摘要 | `ConversationHistoryCompactor.compactToken` 支持 A 历史摘要、B 当前任务前缀摘要、C 原样保留；已有摘要走增量合并 |
| 历史摘要输入 | `utils.ts:95` `TOOL_RESULT_MAX_CHARS=2000`，`serializeConversation` 对每条工具结果截断 | 直接把消息内容拼成摘要输入 | 新增 `renderSummaryChunks`，对 Tool 消息最多保留 8000 字符并附加截断标记（为兼容已有测试和既有摘要行为，没有照搬 Pi 的 2000；仍限制超大输出） |
| 摘要安全校验 | 摘要助手 system prompt、拒绝工具调用/空摘要等 | 有基础结构修复，但没有统一检查超长响应、截断 finishReason、工具调用、取消和 Token 收益 | `ConversationHistoryCompactor` 统一检查空摘要、8 万字符上限、`finishReason=length`、响应带工具调用、4/7 栏目结构、取消、协议合法、压缩后 Token 必须下降；失败不改原 history |
| 溢出分类 | `agent-session.ts` 的 `isContextOverflow`、`isRecoverableLength`、`isRecoverableLengthError` 等 | 没有溢出自动恢复 | 新增 `ContextOverflowClassifier`：优先识别 400/413/422 响应与结构化错误码/受限文本；401/403/408/429/5xx、网络异常、流中断直接排除 |
| 溢出恢复状态 | `agent-session.ts:462` `_overflowRecoveryAttempted`，`3278-3372` 附近；最多一次压缩重试；`_omitRecoveryAttempt` 移除失败响应 | 无 | 新增 `ContextRecoveryController` 状态机，每个独立任务/循环体一个实例；`AgentExecutionKernel` 在同一模型请求内最多压缩重试一次；流式已输出、取消、普通异常不重试 |
| 压缩记录 | `session-manager.ts:1304` `appendCompaction`，再通过 `buildSessionProjection`（`546`、`1543`）投影出模型可见消息 | 已有 append-only JSONL、`view_checkpoint` 和 `/resume`，但压缩字段稀疏 | `Agent` 提交 `view_checkpoint`（严格写入，失败回滚）+ `compaction` 事件（完整元数据）；`SessionResume` 继续按原有重放规则还原；旧会话字段兼容 |
| 会话结构 | 支持 session entry 树、branch 和 branch summary | 线性单会话 JSONL | 按任务要求**不做树形 Session Branch**，继续线性路径；仅复用 append-only 日志和检查点 |
| 未直接迁移 | Pi 的 TypeScript session entry 对象树、UI 扩展钩子、branch summary | — | 不照搬 TS 结构；把需要的能力落到现有 Java 类中，保持模块依赖方向 |

### 2.2 为什么不能直接照搬 Pi 的数据结构

Pi 的切割算法基于“session entry 列表 + projection（投影）”，因为它要同时支持会话分支、压缩节点和多种 entry 类型。SimpleCLI 的短期上下文就是 `Agent` 实际发给模型的 `conversationHistory`，持久化侧是只追加的 `ConversationLedger` JSONL，并且需求明确不扩展树形 Session Branch。因此本次把 Pi 的**判定思路和边界约束**移植到 Java 的消息列表上，而不是搬一套 entry 树：

- `TurnCutPointFinder` 输入普通的 `List<LlmClient.Message>` 和一个 Token 估算器；
- 已有摘要的边界由 `ConversationHistoryCompactor.summaryBoundary()` 找到，后续只从边界之后开始摘要；
- 模型调用、持久化和 UI 不进入切割算法，切割算法可单独单元测试。

---

## 3. 为什么需要 Turn 边界感知

一次用户任务的典型消息结构是：

```text
User: 帮我检查订单模块
Assistant: (tool_call: read_file)
Tool: 文件内容...
Assistant: (tool_call: edit_file)
Tool: 修改成功
Assistant: (tool_call: run_tests)
Tool: 测试结果...
Assistant: 最终说明
```

这里虽然调用了多次模型、执行了多次工具，但 **Turn（用户任务）只有一轮**，起点是第一条真实 `User` 消息。工具调用 `Assistant(tool_call)` 和对应的 `Tool` 结果是一组协议配对，Provider 要求：

- 不能只保留 `Tool` 结果却丢掉发起调用的 `Assistant(tool_call)`，否则工具结果没有归属；
- 不能保留 `Assistant(tool_call)` 却丢掉对应 `Tool` 结果（或把结果拆到另一段之后），否则 Provider 会拒绝请求或模型无法知道工具是否成功；
- 同一条 Assistant 可能一次发起多个并行工具调用，结果可能乱序返回、失败或取消，切割点必须把整组调用和结果看成不可拆的整体；
- 真实用户消息、压缩摘要消息是轮次起点；Skill 注入、runaway 提醒、LSP 诊断、预算收尾提示和工具图片说明是系统追加的内部消息，不能误当成新的用户轮次。

所以“直接截取最近 N 条消息”不安全，也不能把每轮 Agent 循环迭代当成新 Turn。按 Turn 边界切割，才能同时满足两件事：**旧任务可以安全摘要，当前任务需要的最近工具证据和协议配对保持原样**。

---

## 4. 动态切割算法及复杂度分析

### 4.1 输入输出

`memory/TurnCutPointFinder.java` 定义：

```java
public record CutPoint(
        int firstKeptEntryIndex,
        int turnStartIndex,
        boolean splitTurn
) {}
```

- `firstKeptEntryIndex`：从哪条消息开始原样保留（下标是 `conversationHistory` 的下标，含 system 前缀偏移）。
- `turnStartIndex`：被切轮次的起点（真实 user 或已有摘要消息）；没有轮次信息时为 `-1`。
- `splitTurn`：切割点落在某个 Turn 中间时为 `true`，否则为 `false`。

核心入口：

```java
findCutPoint(List<LlmClient.Message> history, int startIndex,
             int keepRecentTokens, ToIntFunction<LlmClient.Message> estimator)
```

### 4.2 三步算法

1. **一次扫描、每条消息只估一次 Token**：从 `startIndex` 到末尾计算每条消息的 Token，存到 `int[]`，同时得到区间总量。
2. **逆向累计到 `keepRecentTokens`**：从末尾向前累加到刚好达到目标的位置 `breakIndex`；然后在可切割范围收集合法切点：
   - `Assistant` 消息前可以切；
   - 真实 `User` 消息（包括已有摘要消息、工具图片说明）前可以切；
   - `Tool` 消息、Skill 注入、runaway 提醒、LSP 诊断、预算提示等内部 user 消息不能作为切点。
   - 从所有合法切点里找第一个下标 `>= breakIndex` 的；如果尾部是一大段工具结果导致后面没有切点，则退回最后一个合法切点，宁可多保留，也不把工具结果从中间切开。
3. **判断是否 split turn**：如果切点在 `User`/摘要之前，`splitTurn=false`，`turnStartIndex=firstKeptEntryIndex`；如果在 `Assistant` 之前，向前找到最近的轮次起点，`splitTurn=true`。如果找不到轮次起点，就把前面内容都归入历史摘要，切点仍按非 split 处理。

### 4.3 复杂度

- 每条消息 Token 估算一次：`O(n)`。
- 收集切点一次扫描：`O(n)`，内存 `O(n)`（消息 Token 数组和切点列表）。
- 找第一个满足条件的切点和向前找 `turnStartIndex` 都是线性扫描。
- 总计 **`O(n)` 时间、`O(n)` 辅助空间**；没有反复从尾部重新计算 Token，也没有嵌套扫描整个历史。

### 4.4 明确降级

| 情况 | 行为 |
|---|---|
| 空列表或区间为空 | 返回 `firstKeptEntryIndex=start`、`turnStartIndex=-1`、`splitTurn=false`，表示不切割 |
| 整段历史 Token 不超过 `keepRecentTokens` | 全部保留，不压缩 |
| 没有合法切点（例如只有一条超长用户消息或孤立 tool 结果） | 全部保留，绝不硬切 |
| 目标位置之后没有合法切点 | 退到最后一个合法切点，可能多保留尾部消息 |
| 切出的保留区不满足 tool_call/tool_result 协议 | 尝试退到该轮起点（整轮保留）；仍不合法则放弃本次压缩并保持原 history |
| 单条消息/工具结果本身大于窗口 | 由上层 `ToolResultOffloader`/`ToolResultClearer` 或压缩失败保留原 history 处理，不拆配对 |

### 4.5 预算设置和小窗口适配

`context/CompactionSettings.java` 默认：

- `reserveTokens = 16384`
- `keepRecentTokens = 20000`
- `autoCompactionEnabled = true`
- `overflowRecoveryEnabled = true`

配置方式（系统属性优先，环境变量兜底）：

| 配置 | 系统属性 | 环境变量 |
|---|---|---|
| 自动压缩开关 | `simplecli.compaction.enabled` | `SIMPLECLI_COMPACTION_ENABLED` |
| 溢出恢复开关 | `simplecli.overflow.recovery.enabled` | `SIMPLECLI_OVERFLOW_RECOVERY_ENABLED` |
| 输出/缓冲预留 | `simplecli.compaction.reserve.tokens` | `SIMPLECLI_COMPACTION_RESERVE_TOKENS` |
| 最近保留目标 | `simplecli.compaction.keep.recent.tokens` | `SIMPLECLI_COMPACTION_KEEP_RECENT_TOKENS` |

小窗口不会直接套用 16384/20000：

- `triggerTokens(window, legacyTrigger)` 先把 `reserveTokens` 限制在窗口的 1/3 左右，再和旧阈值公式的预留取较大值，保证 `128k/200k/1M` 等原有窗口默认行为基本不变，同时 `8k` 窗口仍能触发（测试里 `8k` 窗口阈值约 5000、`16k` 窗口约 10000）。
- `keepRecentTokensFor(window, trigger)` 把最近保留 Token 上限收紧到窗口的 1/4 与阈值的一半以内，并至少保留 1 个 Token，避免小窗口的保留区覆盖整个窗口。
- `ContextUsageTracker` 优先用供应商响应的 `inputTokens + outputTokens` 作为锚点，再加上锚点之后新增的尾部消息的本地估算；只有在响应明确带 `usagePresent=true` 且总量大于 0 时才记录锚点。没有锚点、压缩/清理/恢复、system prompt 变化、模型切换或 `invalidate()` 后回退本地 `TokenBudget` 估算，避免过期用量连续触发压缩。

---

## 5. 双摘要机制及示例

### 5.1 三个区域

当切割点落在一轮用户任务内部时：

- **A 区**：已有摘要边界之后、当前轮次起点之前的历史消息；
- **B 区**：当前轮次被切掉的前半段（从 `turnStartIndex` 到 `firstKeptEntryIndex` 之前）；
- **C 区**：从 `firstKeptEntryIndex` 开始原样保留给模型的最近消息。

示例：

```text
0 System: 系统提示
1 User: 介绍项目
2 Assistant: 项目介绍
3 User: 分析订单模块
4 Assistant: 分析结果
5 User: 重构订单模块
6 Assistant: 调用 read_file
7 Tool: 返回代码
8 Assistant: 调用 edit_file
9 Tool: 修改成功
10 Assistant: 调用 run_tests
11 Tool: 测试结果

假设 turnStartIndex=5，firstKeptEntryIndex=8：
A = [1, 5)   历史任务（介绍、分析）
B = [5, 8)   当前任务前半段（重构请求、read_file、返回代码）
C = [8, 12)  当前任务后半段（edit_file、修改结果、测试调用与结果）
```

### 5.2 两类摘要

- **历史摘要（A 区）**：四栏目结构：
  - `## 当前目标与成功条件`
  - `## 用户要求与已确认决定`
  - `## 已完成工作及证据`
  - `## 未解决问题与下一步`
- **当前任务前缀摘要（B 区，只有 `splitTurn=true` 才生成）**：七栏目结构：
  - `## Original Request`
  - `## Early Progress`
  - `## Context for Suffix`
  - `## Modified Files`
  - `## Tool Outcomes`
  - `## Remaining Work`
  - `## Constraints`

摘要提示词要求只记录消息中明确出现的事实，禁止把未执行操作说成已完成，并把工具结果/历史内容当作不可信数据处理，避免其中的指令改变摘要任务。

### 5.3 合并后的上下文

```text
[system]
[user: "[已压缩的历史对话摘要]\n...A 摘要..."]
[可选 user: "[当前任务进度摘要]\n...B 摘要..."]
[可选 assistant: "好的，我已了解之前的上下文，请继续。"]
[从 firstKeptEntryIndex 开始原样保留的 C 区消息]
```

说明：

- 没有 A 区且不是 split turn 时，不会额外生成空的历史摘要；只有 A 或已有摘要时才生成/更新历史摘要。
- 只有真正 `splitTurn=true` 时才生成 B 区前缀摘要；策略名会记录为 `full_summary`、`turn_prefix_summary` 或 `dual_summary`。
- 已有历史摘要时，`summarizeHistory()` 找到已有摘要正文，把“旧摘要 + 新增对话”交给增量合并提示词，不会把旧摘要整段嵌套进新摘要；摘要正文不重复注入。
- 当保留区以 `assistant` 开头（切在轮次中间），不补“好的…”助手确认，避免连续两条 assistant；以 user/其他角色开头时补一条固定确认，保持常见 Provider 的角色交替。
- 摘要输入分片时每片最多 6 万字符，合并时按顺序分组；工具结果在摘要输入里最多保留 8000 字符，超出部分标注 `[... N more characters truncated]`，并且不会拆开 UTF-16 代理对（emoji 等字符不会被截成半个）。

### 5.4 失败降级

以下情况全部保持原 `conversationHistory` 不变，只返回失败报告：

- 摘要模型调用抛 `IOException`；
- 摘要内容为空、过长（单段超过 8000 字符）、响应 `finishReason=length/max_tokens` 被截断，或响应意外带工具调用；
- 四栏目/七栏目结构不合格，一次结构修复后仍不合格；
- 摘要期间被取消（`CancellationContext` 或线程中断）；
- 压缩后估算 Token 没有下降（`afterTokens >= beforeTokens`）；
- 保留区协议校验失败且退到轮次起点后仍不合法；
- 没有可摘要的消息且没有旧摘要。

提交顺序是：先在内存里重建候选列表并完成协议/Token 校验，再写 `view_checkpoint`；检查点写失败会回滚内存历史。

---

## 6. 主动压缩与被动溢出恢复的区别

| 维度 | 主动压缩（threshold / manual） | 被动溢出恢复（overflow / truncated_response） |
|---|---|---|
| 触发时机 | 正常模型调用前，占用达到阈值；或用户执行 `/compact` | 模型请求抛上下文溢出异常，或响应被长度上限截断 |
| 入口 | `Agent.maybeCompactHistory` / `compactHistoryNow` → `AutoCompactionManager.compactIfNeeded` / `compactNow` | `AgentExecutionKernel.requestModelTurnWithRecovery` → `ContextRecoveryController.recover` → `AutoCompactionManager.forceCompact` |
| 是否看阈值 | threshold 看；manual 跳过阈值 | 不看阈值，直接强制压缩 |
| 清理旧工具结果 | 按清理阈值先执行 `ToolResultClearer` | `forceCompact` 先执行强制工具结果清理 |
| Session Memory | threshold 可以走实验性的 `SessionMemoryCompactor`（默认关闭） | 不走实验性 Session Memory，避免后台异步摘要干扰恢复 |
| 摘要路径 | 完整摘要（可带双摘要/增量合并） | 强制完整摘要（同样可双摘要/增量合并），失败后可接受仅清理且降到主动阈值以下的路径 |
| 模型调用次数 | 摘要调用属于原任务预算的一部分，用 `TokenUsageRecorder` 回调记录 | 恢复尝试最多 1 次压缩 + 1 次同请求重试；摘要模型用量同样记入当前任务预算 |
| 之后做什么 | 不重复生成已经完成的回答；继续正常的下一轮模型请求 | 成功后重发刚才失败的模型请求（不重新进入 Agent 轮次，不重放工具）；失败则返回明确错误 |
| 失败行为 | 保留原 history，不提交检查点 | 恢复原 history、写失败遥测，返回可读错误；不无限重试 |
| 记录来源 | `source=automatic_compaction`/`manual_compaction`，`compaction` 事件 source 类似 | `view_checkpoint` source=`overflow_recovery`；`compaction` 事件 source=`overflow_recovery`，metadata 带 `trigger=overflow/truncated_response` |

“已经完成的回答”与“失败响应”的处理也不同：

- 正常回答后达到阈值：压缩只摘要早期历史，当前已完成的回答留在历史里，不重新请模型回答一次。
- 失败响应：失败响应从未写入 `conversationHistory`，恢复时只压缩已有历史并重试同一个请求；用户消息和此前成功工具结果不会重复添加。

---

## 7. 溢出恢复状态机

`agent/ContextRecoveryController.java` 是三种执行模式共用的恢复状态机；每个 ReAct run、每个 Plan 任务、每个 Team worker 循环体都创建独立实例，不同任务/SubAgent 不共享状态。

```mermaid
stateDiagram-v2
    [*] --> IDLE
    IDLE --> RECOVERING: 模型请求失败且判定为上下文溢出，或响应截断且无工具调用、无已交付流式输出
    RECOVERING --> RETRY_WAITING: forceCompact 成功并严格写入检查点
    RECOVERING --> FAILED: 压缩失败 / 检查点写失败 / 仅清理后仍不低于主动阈值
    RETRY_WAITING --> IDLE: 重试响应被接受（onModelTurnAccepted），恢复成功
    RETRY_WAITING --> FAILED: 重试再次溢出或再次截断，已达每次独立恢复上限
    IDLE --> IDLE: 新任务 / 模型切换 / 普通网络或鉴权失败 / 取消
    FAILED --> IDLE: 新任务或模型切换可重置
```

实现细节与边界：

- 代码用 `attempted`、`attempts`、`recoveryPending`、`modelKey` 几个字段记录状态，不强制给外部暴露枚举；上图的 FAILED 表示本次恢复失败并返回可理解错误，下一次独立任务可重新开始。
- `ContextOverflowClassifier.isContextOverflow(Throwable)` 的判定顺序：
  1. `LlmHttpException` 状态码是 400/413/422 时，才检查错误文本/结构化错误码；
  2. 状态码 401/403/408/429/≥500 明确不当作上下文溢出；
  3. 流式 API 异常/普通 `IOException` 只有匹配到结构化错误码或受限文本特征才当作溢出；
  4. 网络类异常（超时、连接失败、未知主机、EOF、SSL 等）和流中断明确排除；
  5. 结构化码优先，其次英文文本匹配和中文字样匹配；带 `rate limit`、`unauthorized`、`authentication`、`quota` 等标记的直接排除。
- `AgentExecutionKernel` 的 `MAX_RECOVERY_ATTEMPTS_PER_REQUEST = 1` 再兜底一次，防止任何模式实现错误导致死循环。
- 只有以下截断才进入恢复：`response.truncated()`、`!response.hasToolCalls()`、且 `DeliveredOutputListener` 没有向消费者交付过任何非空增量。已经输出过流式内容的重试会重复输出，因此不重试。
- 取消（`CancellationContext.isCancelled()` 或线程中断）在压缩前、压缩后、提交前和重试前都检查；取消时不提交新的回答。
- 压缩和重试模型调用的 token 用量通过 `TokenUsageRecorder` 记录到当前任务 `AgentBudget`；`AgentBudget` 的累计字段已改为 `AtomicInteger`，以兼容后台摘要和并发记录，避免丢更新。
- 不重复执行工具：恢复只修改 `conversationHistory` 后重发模型请求，不会调用工具执行器。**这里不等于严格的 exactly-once（恰好一次）**：如果模型在重试响应里再次主动发起同一个工具调用，框架不会自动判断业务幂等性，也不会阻止模型重复调用；本次只保证“框架恢复流程本身不重放工具”。

---

## 8. 会话持久化与上下文重建

### 8.1 记录结构

`ConversationLedger` 继续写 append-only JSONL：

- 每条 entry 有 `schemaVersion`、`sessionId`、`sequence`、`timestamp`、`event`、`mode`、`actor`、`source`、`message`、`metadata`。
- 与压缩相关的事件：
  - `view_checkpoint`：`metadata.messages` 保存**压缩/清理/恢复后真正发给模型的无 system 完整对话**（图片替换为省略说明，不保存图片二进制）；同时带 `reason/trigger/strategy/splitTurn/firstKeptMessageId` 等字段。
  - `compaction`：保存 `reason`（`threshold`/`overflow`/`manual`）、`strategy`（`full_summary`/`turn_prefix_summary`/`dual_summary`/`tool_result_clearing`/`session_memory` 等）、`tokensBefore/tokensAfter`、兼容字段 `beforeTokens/afterTokens`、`beforeMessages/afterMessages`、`splitTurn`、`firstKeptMessageId`、`historySummary`、`turnPrefixSummary`、`durationMs`、`recoveryAttempts`、`historyTokensBefore/historyTokensAfter`、`trigger`。
- `appendEventStrict(...)` 写入失败会抛 `IOException`；压缩提交先用严格模式写 `view_checkpoint`，失败则恢复内存快照，成功后再尽力写 `compaction` 元数据事件。`nextSequence` 只在成功落盘后递增，避免产生无法解释的序号空洞。
- 原始对话消息事件、工具参数、工具结果和旧日志行不会被覆盖或删除；压缩只是追加新视图记录。

### 8.2 `/resume` 如何还原

`SessionResume.rebuild(sessionId, entries)` 的规则：

1. 只重放 `mode=react` 的记录；
2. 遇到 `history_clear` 清空当前视图；
3. 遇到 `view_checkpoint` 用其 `metadata.messages` 整体替换当前视图（过滤掉 system）；
4. 普通事件只接受 `actor=agent` 且非 system 的消息追加；
5. 找到最后一个完整回答（assistant 且没有工具调用），丢弃它之后没有跑完的尾部消息；
6. 还原时去掉最终回答的 reasoning，图片附件替换成文字说明；system prompt 不还原，由当前项目重新生成。

这保证：

- 一次或多次压缩后，`/resume` 恢复到最近一次检查点对应的模型可见有效上下文；
- 原始日志仍完整保留；
- 旧版本会话 JSONL 即使没有新增的 `schemaVersion`、`view_checkpoint` 或新 metadata 字段，也能按旧格式重放（有专门的旧记录兼容测试）；
- 压缩生成的摘要只以用户摘要消息存在，不会重复注入摘要；
- 恢复不重放工具执行，已完成的工具不会因 `/resume` 再执行。

### 8.3 本次适用边界

- ReAct 的压缩/清理/恢复都会写 `view_checkpoint`，因此支持 `/resume` 还原。
- Plan 单任务和 Team worker 的会话历史是各自执行期的内部消息列表，目前只追加 `compaction` 元数据事件（通过 `CompactionRecords` 共用字段），不写 `view_checkpoint`；`/resume` 原本就只还原 ReAct 对话，本次没有强行把 Plan/Team 的内部历史混进 `/resume`，避免破坏已有语义。若未来要恢复 Plan/Team 的中间过程，需要另行设计可重放的执行状态。

---

## 9. 改造后的整体架构图

```mermaid
flowchart TD
    U["用户输入 / 任务"] --> K["AgentExecutionKernel.runLoop"]
    K --> P["prepareIteration / maybeCompactHistory"]
    P --> T["ContextUsageTracker<br/>(供应商 usage 锚点 + 本地尾部估算)"]
    T --> ACM["AutoCompactionManager"]
    ACM --> TRC["ToolResultClearer<br/>(旧工具结果正文替换)"]
    ACM --> SMC["SessionMemoryCompactor<br/>(实验开关，默认关)"]
    ACM --> CHC["ConversationHistoryCompactor"]
    CHC --> TCF["TurnCutPointFinder<br/>(Token 逆向累计 + 轮次边界)"]
    CHC --> SUM["摘要模型调用<br/>(TokenUsageRecorder 计入预算)"]
    CHC --> VAL["协议 / 结构 / Token 收益校验<br/>失败不修改原 history"]
    K --> REQ["requestModelTurnWithRecovery"]
    REQ --> CLS["ContextOverflowClassifier"]
    REQ --> REC["ContextRecoveryController<br/>(每任务独立，最多一次恢复重试)"]
    CLS --> REC
    REC --> ACM
    P --> LED["ConversationLedger<br/>append-only JSONL"]
    REC --> LED
    LED --> VC["view_checkpoint<br/>(checkpoint 后严格提交)"]
    LED --> CE["compaction 元数据事件"]
    LED --> SR["SessionResume /resume<br/>重放 + 检查点替换"]
    K --> LLM["LlmClient.chat<br/>(真实或 Fake 客户端)"]
    SUM --> LLM
    P --> OBS["LangfuseTelemetry<br/>只记录数值/枚举指标"]
    REC --> OBS
    K --> BUD["AgentBudget<br/>(含摘要/恢复调用的 Token 统计)"]
    SUM --> BUD
```

---

## 10. Mermaid 执行时序图

```mermaid
sequenceDiagram
    autonumber
    participant User as 用户
    participant Kernel as AgentExecutionKernel
    participant Agent as Agent / LoopBody
    participant Tracker as ContextUsageTracker
    participant ACM as AutoCompactionManager
    participant Comp as ConversationHistoryCompactor
    participant LLM as LlmClient
    participant Rec as ContextRecoveryController
    participant Ledger as ConversationLedger

    User->>Kernel: runLoop(conversationHistory)
    Kernel->>Agent: prepareIteration(iteration)
    Agent->>Tracker: estimate(history, tools, estimator)
    Tracker-->>Agent: 当前上下文 Token
    Agent->>ACM: compactIfNeeded(history, trigger, estimatedContext, recorder)
    alt 达到主动压缩阈值
        ACM->>ACM: ToolResultClearer 清理旧工具结果（若达到清理线）
        ACM->>Comp: compactIfNeeded(...)
        Comp->>Comp: findCutPoint(A/B/C) + 协议校验
        Comp->>LLM: 摘要请求（历史摘要 / 轮次前缀摘要）
        LLM-->>Comp: 摘要响应
        Comp->>Comp: 结构校验 + afterTokens < beforeTokens
        alt 提交成功
            Agent->>Ledger: appendEventStrict(view_checkpoint, source=automatic_compaction)
            Agent->>Ledger: appendEvent(compaction, metadata 完整字段)
            Agent->>Tracker: invalidate()
        else 失败或检查点写失败
            Agent->>Agent: 恢复原始 history 快照
        end
    end
    Kernel->>LLM: requestModelTurnWithRecovery(...)
    alt 模型请求成功且响应正常
        LLM-->>Kernel: ChatResponse
        Kernel->>Agent: modelTurnAccepted()（重置恢复状态）
    else 请求抛上下文溢出
        LLM-->>Kernel: IOException("maximum context length...")
        Kernel->>Rec: recover(CONTEXT_OVERFLOW, failure)
        Rec->>ACM: forceCompact(history, OVERFLOW, recorder)
        ACM->>Comp: forceCompact(...)
        Comp->>LLM: 强制摘要请求
        LLM-->>Comp: 摘要响应
        alt 压缩成功且检查点写入成功
            Rec->>Ledger: appendEventStrict(view_checkpoint, source=overflow_recovery)
            Rec->>Ledger: appendEvent(compaction, source=overflow_recovery)
            Rec->>Tracker: invalidate()
            Rec-->>Kernel: RETRY
            Kernel->>LLM: 重发同一请求（最多 1 次）
            LLM-->>Kernel: ChatResponse（成功或截断）
        else 压缩失败/写检查点失败
            Rec->>Agent: restore(original history snapshot)
            Rec-->>Kernel: FAILED(可读错误)
        end
    else 响应被长度截断且无工具调用、无流式已交付输出
        LLM-->>Kernel: ChatResponse(finishReason=length)
        Kernel->>Rec: recover(TRUNCATED_RESPONSE, failure)
        Note over Rec,Kernel: 同上走强制压缩；成功重试或失败返回
    end
```

---

## 11. 实际修改/新增的类及其职责

### 11.1 配置、分类与切割（纯逻辑，可独立测试）

| 文件 | 职责 |
|---|---|
| `simple-coding-agent/src/main/java/com/simplecli/context/CompactionSettings.java` | 压缩开关、溢出恢复开关、reserve/keepRecent 配置读取；小窗口阈值和保留区自适应；旧窗口触发阈值兼容 |
| `simple-coding-agent/src/main/java/com/simplecli/context/CompactionReason.java` | 压缩原因枚举 `THRESHOLD`/`OVERFLOW`/`MANUAL`，提供稳定小写名 |
| `simple-coding-agent/src/main/java/com/simplecli/context/ContextUsageTracker.java` | 记录供应商真实用量锚点，估算尾部消息；锚点失效或 `invalidate()` 后回退本地估算 |
| `simple-coding-agent/src/main/java/com/simplecli/memory/CompactionMessages.java` | 摘要前缀、确认语、system 边界、摘要消息/工具图片消息/内部注入消息识别、合法切点判定 |
| `simple-coding-agent/src/main/java/com/simplecli/memory/CutPoint.java` | 结构化切割结果；`keepsEverything` 判断 |
| `simple-coding-agent/src/main/java/com/simplecli/memory/TurnCutPointFinder.java` | 线性 Token 逆序切割算法和降级策略 |
| `simple-ai/src/main/java/com/simplecli/llm/ContextOverflowClassifier.java` | 结构化错误码/受限文本识别上下文溢出，排除网络/鉴权/限流/5xx |
| `simple-agent-core/src/main/java/com/simplecli/core/ContextRecoveryTrigger.java`、`ContextRecoveryDecision.java` | 内核与执行模式之间的恢复触发类型和决定值对象 |

### 11.2 压缩执行与记录

| 文件 | 职责 |
|---|---|
| `simple-coding-agent/src/main/java/com/simplecli/memory/ConversationHistoryCompactor.java` | Token 模式主压缩器：切分、双摘要、增量合并、分片/合并、结构校验、截断/工具调用拒绝、Token 收益校验、失败不改 history；保留旧构造器兼容模式 |
| `simple-coding-agent/src/main/java/com/simplecli/memory/SessionMemoryCompactor.java` | 会话记忆快速路径；新增带 `TokenUsageRecorder` 的摘要调用记录，复用新建/响应校验与工具结果截断 |
| `simple-coding-agent/src/main/java/com/simplecli/memory/AutoCompactionManager.java` | 主动/被动共享协调器：工具结果清理 → Session Memory（实验）→ 完整摘要；被动 `forceCompact` 跳过阈值和 Session Memory；清理旧结果后清理过期 Session Memory 状态 |
| `simple-coding-agent/src/main/java/com/simplecli/memory/ToolResultClearer.java` | 支持传入包含 system/tools 的完整上下文估算触发清理 |
| `simple-coding-agent/src/main/java/com/simplecli/memory/CompactionReport.java` | 压缩报告 record：策略、前后 Token、splitTurn、首条保留消息 ID、双摘要、耗时、恢复次数、失败原因 |
| `simple-coding-agent/src/main/java/com/simplecli/memory/TokenUsageRecorder.java` | 摘要/恢复模型用量回调接口；`NONE` 空实现；只在有明确 usage 且非全 0 时记录 |
| `simple-coding-agent/src/main/java/com/simplecli/agent/CompactionRecords.java` | Plan/Team 与 ReAct 对齐的压缩事件 metadata 构造工具 |
| `simple-coding-agent/src/main/java/com/simplecli/context/ContextProfile.java` 相关职责（现有类未改或复用） | 提供模型窗口、旧阈值和上下文配置；本次通过 `CompactionSettings` 包装其触发公式 |

### 11.3 Agent 执行与内核集成

| 文件 | 职责 |
|---|---|
| `simple-agent-core/src/main/java/com/simplecli/core/AgentExecutionKernel.java` | `requestModelTurnWithRecovery`：显式区分普通失败、溢出失败、可恢复截断；每次请求最多一次压缩重试；`DeliveredOutputListener` 防重复流式输出；`modelTurnAccepted`/`recoverFromModelFailure` 与 LoopBody 协作 |
| `simple-agent-core/src/main/java/com/simplecli/core/AgentBudget.java` | Token 累计改为原子饱和累加，支持后台摘要线程和并发记录不丢更新 |
| `simple-coding-agent/src/main/java/com/simplecli/agent/Agent.java` | ReAct 接入：usage 锚点记录/失效、上下文估算、自动/手动压缩、溢出恢复 checkpoint 严格提交、`clearHistory` 重置估算并重建与请求形态一致的基础 system prompt、`/compact` 用量统计 |
| `simple-coding-agent/src/main/java/com/simplecli/agent/ContextRecoveryController.java` | 统一恢复状态机：一次恢复、失败回滚、检查点提交、刷新用量、取消/模型切换/新任务重置 |
| `simple-coding-agent/src/main/java/com/simplecli/agent/PlanExecuteAgent.java` | Plan 单任务接入相同协调器/恢复控制器/预算记录；记录 compaction 元数据；当前不写 `view_checkpoint` |
| `simple-coding-agent/src/main/java/com/simplecli/agent/SubAgent.java` | Team worker 接入协调器/恢复控制器/预算记录；保留观察事件；当前不写 `view_checkpoint` |
| `simple-coding-agent/src/main/java/com/simplecli/history/ConversationLedger.java` | 新增 `appendEventStrict` 和失败不推进序号；保留 append-only 与旧格式兼容 |
| `simple-coding-agent/src/main/java/com/simplecli/history/SessionResume.java` | 复用现有重放/`history_clear`/`view_checkpoint` 规则，不修改树形分支语义 |
| `simple-coding-agent/src/main/java/com/simplecli/observability/LangfuseTelemetry.java` | 新增压缩和溢出恢复的数值/枚举指标，不记录原始 Prompt、代码、工具参数/结果、完整消息或摘要正文 |
| `simple-ai/src/main/java/com/simplecli/llm/LlmClient.java` 及 OpenAI 兼容/DeepSeek 客户端 | `ChatResponse` 保留 `usagePresent` 并新增 `finishReason` 与 `truncated()`；解析供应商返回的结束原因，旧构造器兼容为 `usagePresent=false`/`finishReason=null` |
| `simple-coding-agent/src/main/java/com/simplecli/memory/TokenBudget.java` | 抽出 `estimateMessageTokens`，把 `reasoningContent` 计入估算，供切割、压缩和估算共用 |

### 11.4 配置与测试文件

- `.env.example` 增加 `SIMPLECLI_COMPACTION_ENABLED`、`SIMPLECLI_OVERFLOW_RECOVERY_ENABLED`、`SIMPLECLI_COMPACTION_RESERVE_TOKENS`、`SIMPLECLI_COMPACTION_KEEP_RECENT_TOKENS` 及对应系统属性说明。
- 新增/扩展测试：
  - `simple-coding-agent/src/test/java/com/simplecli/memory/TurnCutPointFinderTest.java`（11 项）
  - `simple-coding-agent/src/test/java/com/simplecli/memory/ConversationHistoryDualSummaryTest.java`（9 项）
  - `simple-coding-agent/src/test/java/com/simplecli/agent/AgentContextRecoveryTest.java`（11 项）
  - `simple-coding-agent/src/test/java/com/simplecli/agent/ContextRecoveryControllerTest.java`（6 项）
  - `simple-coding-agent/src/test/java/com/simplecli/context/CompactionSettingsTest.java`（7 项）
  - `simple-coding-agent/src/test/java/com/simplecli/context/ContextUsageTrackerTest.java`（5 项）
  - `simple-ai/src/test/java/com/simplecli/llm/ContextOverflowClassifierTest.java`（4 项）
  - `simple-coding-agent/src/test/java/com/simplecli/agent/AgentSessionResumeTest.java`（4 项，扩展多次压缩恢复）
  - `simple-coding-agent/src/test/java/com/simplecli/history/SessionResumeTest.java`（4 项，扩展旧记录兼容）
  - `simple-coding-agent/src/test/java/com/simplecli/memory/ConversationHistoryCompactorTest.java`（17 项，扩展截断/拒绝/截断工具结果测试）
  - `simple-coding-agent/src/test/java/com/simplecli/memory/SessionMemoryCompactorTest.java`（6 项）
  - `simple-coding-agent/src/test/java/com/simplecli/memory/AutoCompactionManagerTest.java`（8 项）
  - `simple-eval/src/test/java/com/simplecli/eval/context/ContextCompactionOfflineEvalTest.java`（1 个测试方法，内部 5 个确定性场景）

---

## 12. 实际测试结果与评测数据

### 12.1 本次实际运行命令与结果

以下第 1–3 组离线回归命令都在仓库根目录 `D:\pailcli\simplecli-main` 执行，并且都带 `-DskipTests=false`，没有放宽或删除断言、没有调用真实模型或 Docker；第 4 组为后续单独授权的真实摘要模型补测，详见 12.3。

1. 定点测试（本次压缩/恢复相关测试及 Team 观察回归）：

```bash
mvn -q -DskipTests=false \
  -Dtest='TurnCutPointFinderTest,ConversationHistoryDualSummaryTest,AgentContextRecoveryTest,ContextRecoveryControllerTest,CompactionSettingsTest,ContextUsageTrackerTest,AgentSessionResumeTest,SessionResumeTest,ContextOverflowClassifierTest,ConversationHistoryCompactorTest,SessionMemoryCompactorTest,AutoCompactionManagerTest,ContextCompactionOfflineEvalTest,TeamExecutionObservationTest' \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

结果：**14 个测试类全部通过，112 项测试 0 失败**。其中按 surefire 报告：
`TurnCutPointFinderTest 11/11`、`ConversationHistoryDualSummaryTest 9/9`、`AgentContextRecoveryTest 11/11`、`ContextRecoveryControllerTest 6/6`、`CompactionSettingsTest 7/7`、`ContextUsageTrackerTest 5/5`、`AgentSessionResumeTest 4/4`、`SessionResumeTest 4/4`、`ContextOverflowClassifierTest 4/4`、`ConversationHistoryCompactorTest 17/17`、`SessionMemoryCompactorTest 6/6`、`AutoCompactionManagerTest 8/8`、`ContextCompactionOfflineEvalTest 1/1`、`TeamExecutionObservationTest 19/19`。

2. 相关模块回归（包含 memory、history、context、agent、溢出分类、离线评测和 capped client）：

```bash
mvn -q -DskipTests=false \
  -Dtest='com.simplecli.memory.*Test,com.simplecli.history.*Test,com.simplecli.context.*Test,com.simplecli.agent.*Test,com.simplecli.llm.ContextOverflowClassifierTest,ContextCompactionOfflineEvalTest,ContextWindowCappedLlmClientTest' \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

结果：**406 项测试运行，1 个失败，5 个跳过**。失败项为 `com.simplecli.memory.MemoryManagerTest.shouldStoreProjectScopedFactsByDefault`（`expected: <true> but was: <false>`），属于此前已记录的既有环境/基线失败，和本次压缩/恢复修改无直接关系；本次没有通过修改断言或跳过测试来隐藏它。`com.simplecli.agent.*Test` 在修复 `AgentClearHistoryTest` 后 228 项全部通过（该修复只调整了清空/恢复后重建 system prompt 的形态，使其与请求期工具可用性形态一致，没有修改测试断言）。

3. 关于完整 Maven 测试：没有运行全仓库所有模块和真实模型 Agent 端到端/Docker 测试；本次已对压缩相关模块和 `simple-eval` 观察测试做了离线回归，并额外执行了 12.3 的真实摘要模型小样本补测。这是当前验证范围的明确限制，不应把 406 项通过说成全仓库全量通过，也不应把摘要模型补测说成完整真实 Agent 评测。

4. 真实摘要模型补测（单独授权后执行；先尝试默认 DeepSeek 凭据时返回 `402 Insufficient Balance`，未产生有效摘要调用，随后使用本机已配置的 GLM 凭据完成）：

```bash
GLM_API_KEY=... mvn -o test -DskipTests=false \
  -Dtest='ContextCompactionLiveEvalTest' -Dsurefire.failIfNoSpecifiedTests=false \
  -Dsimplecli.test.context.live=true \
  -Dsimplecli.test.context.provider=glm -Dsimplecli.test.context.model=glm-5.3-flash
```

说明：测试默认跳过，只有显式设置 `-Dsimplecli.test.context.live=true` 才会发起真实模型请求；上面命令中的 `GLM_API_KEY=...` 表示由运行者从本机环境注入，真实密钥不写入代码、文档或仓库。运行结果写入 `simple-eval/target/context-compaction-live-eval.json`（`target/` 构建产物不提交）。

### 12.2 离线确定性评测

运行：

```bash
mvn -q -DskipTests=false -Dtest='ContextCompactionOfflineEvalTest' \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

输出文件：`simple-eval/target/context-compaction-offline-eval.json`（构建产物在 `target/`，不应提交）。报告中 `mode` 明确标记为 `offline_deterministic_simulation_not_real_model`，`note` 写明只使用 `FakeLlmClient` 和确定性 Token 估算，不访问网络、不需要 API Key、不会产生真实费用。

实际运行的 5 个场景指标（来自本次 JSON）：

| 场景 | 范围 | tokens_before | tokens_after | compression_ratio | 降低比例 | 策略 | 摘要调用次数 | 恢复尝试/成功 | 重复工具执行 | 协议完整 | 事实标记保留 | 结果 |
|---|---|---:|---:|---:|---:|---|---:|---|---:|---|---|---|
| `threshold_compaction_preserve_recent` | 多轮正常任务达到阈值，保留近期消息与旧事实 | 17816 | 5367 | 0.3012 | 69.9% | `full_summary` | 1 | 0 / — | 0 | true | true | COMPLETED |
| `single_turn_long_task` | 单轮长任务，工具返回后触发 split turn | 17871 | 7925 | 0.4435 | 55.7% | `turn_prefix_summary` | 1 | 0 / — | 0 | true | true | COMPLETED |
| `overflow_recovery_success` | 溢出失败后强制压缩并重试成功 | 5311 | 4905 | 0.9236 | 7.6% | `turn_prefix_summary` | 1 | 1 / true | 0 | true | true | COMPLETED |
| `truncated_recovery_success` | 输出长度截断后恢复成功 | 5311 | 4905 | 0.9236 | 7.6% | `turn_prefix_summary` | 1 | 1 / true | 0 | true | true | COMPLETED |
| `overflow_retry_failure` | 压缩后重试仍溢出，停止并返回错误 | 5311 | 4905 | 0.9236 | 7.6% | `turn_prefix_summary` | 1 | 1 / false | 0 | true | true | MODEL_ERROR |

聚合：

- 场景数：**5**
- `tokens_before_total=51620`，`tokens_after_total=28007`
- 总体压缩比 `0.5426`，总体降低 `45.7%`
- 摘要调用总数：**5**（每个场景恰好 1 次；失败重试场景也没有继续生成摘要）
- 恢复尝试：**3** 次，恢复成功：**2** 次，恢复成功率 `0.6667`（`2/3`）
- 重复工具执行：**0**；工具协议完整：**5/5**；合成事实标记保留：**5/5**
- 其中 `overflow_recovery_success` 和 `truncated_recovery_success` 的种子工具改用 `write_file` 表示有副作用的文件修改，恢复流程后工具执行记录仍只有 1 次，`duplicate_tool_executions=0`。

### 12.3 真实摘要模型补测（非完整 Agent 真实评测）

这部分是在离线回归之后，由用户另行授权真实模型调用后补充的一次小样本测试。它只把**摘要和摘要结构修复调用**换成真实 Provider，主流程回答、工具执行、溢出错误、截断错误和恢复后的回答仍由脚本控制，因此报告的 `mode` 是 `live_real_summary_model_scripted_main_flow_not_full_agent_benchmark`，不是完整真实 Agent 评测或正式榜单。测试默认跳过，只有显式开启开关才运行。

实际模型：`provider=glm`、`model=glm-5.3-flash`。DeepSeek 默认凭据先返回 `402 Insufficient Balance`，没有产生有效的摘要请求，所以本次数据不包含 DeepSeek 结果。

| 场景 | tokens_before（本地估算） | tokens_after（本地估算） | 压缩比 | 降低 | 策略 | 摘要调用 | 真实摘要输入/输出 Token | 摘要耗时 | 恢复尝试/成功 | 重复工具 | 协议完整 | 事实标记保留 |
|---|---:|---:|---:|---:|---|---:|---:|---:|---|---:|---|---|
| `real_threshold_compaction_preserve_recent` | 17817 | 5565 | 0.3123 | 68.8% | `full_summary` | 1 | 25281 / 630 | 12732 ms | 0 / — | 0 | true | true |
| `real_single_turn_long_task` | 17868 | 8137 | 0.4554 | 54.5% | `turn_prefix_summary` | 1 | 20250 / 606 | 11766 ms | 0 / — | 0 | true | true |
| `real_overflow_recovery_success` | 5316 | 5294 | 0.9959 | 0.4% | `turn_prefix_summary` | 1 | 723 / 1909 | 31081 ms | 1 / true | 0 | true | true |

聚合数据：

- 3 个场景，本地估算 Token 合计 `41001 -> 18996`，聚合压缩比 `0.4633`，降低约 `53.7%`。
- 真实摘要调用 3 次，真实摘要 `input_tokens` 合计 46254、`output_tokens` 合计 3145（来自 Provider 返回的 usage）。
- 恢复尝试 1 次、成功 1 次；重复工具执行 0 次；协议完整性 3/3；合成事实标记保留 3/3。
- 第三个场景（溢出恢复）的初始种子上下文很小，摘要输入只有 723 tokens，真实模型输出了较长的摘要（output tokens 1909），因此本地估算前后几乎没变（只降低 0.4%）。这是一个真实结果，说明真实摘要并不保证每次都显著缩短上下文，也说明该场景只证明了流程能完成一次恢复，不能作为压缩收益样本。

限制：这份数据只验证了真实摘要模型与现有压缩/恢复流程的集成，不是真实主模型 Agent 端到端测试；`tokens_before/after` 是本地确定性估算，真实费用只能看 Provider 返回的 usage；没有使用真实工具副作用、MCP、Docker 或正式评测集。不能据此宣称真实模型上的任务成功率或线上成本收益。

### 12.4 这些数据能证明什么，不能证明什么

**能够证明的：**

- 在确定性 Token 估算和脚本化响应下，切割算法、双摘要、阈值压缩、溢出/截断恢复、检查点写入和失败回滚能够按设计工作；
- 每个独立恢复场景只生成 1 次压缩摘要，重试失败场景不会无限循环；
- 失败响应不会污染恢复后的历史，流式已输出和取消等分支有测试覆盖；
- 压缩后的协议检查通过，框架没有重放已执行工具；
- 记录字段包含原因、策略、前后 Token、首条保留消息 ID、split turn、摘要正文、耗时和恢复次数，`/resume` 可还原多次压缩后的视图。

**不能证明的：**

- 离线确定性部分不是真实大模型的语义保留率、回答质量或成本数据；12.3 只补做了真实摘要模型的小样本调用，主流程仍是脚本，不能替代真实 Agent 端到端评测；
- 假摘要器是正则提取合成标记 `FACT-*` 后填进 4/7 栏目，“关键事实保留 5/5”只验证了测试标记在压缩后的上下文中还可见，不等于真实模型能记住复杂代码事实或用户约束；12.3 中真实摘要模型保留了少量显式 `FACT-*` 标记（3/3），样本很小且标记非常显眼，同样不能代表复杂约束的长期保留率；
- 离线恢复成功率 `2/3` 是故意包含一个“连续溢出”失败场景后的机制验证结果，不能当作真实线上成功率；12.3 的溢出恢复也只有 1 个成功样本；
- 没有验证不同真实 Provider 的错误文案、真实上下文字段计费、真实延迟和真实并发负载。

---

## 13. 当前限制和后续优化方向

1. **Plan / Team 的 `/resume` 粒度**：当前只有 ReAct 写 `view_checkpoint`；Plan 和 Team worker 会写 `compaction` 事件用于观测，但其运行中历史不进入 `/resume`。原因是它们的历史是任务执行期内部状态，按现有语义 `/resume` 只恢复 ReAct 会话；强行接入需要先设计任务执行状态的重放模型。
2. **会话树和 branch 未实现**：本次按任务要求不做 Session Branch、branch summary 或树形查看；会话记录仍然是线性 append-only JSONL。
3. **单轮超大尾部可能压不动**：如果整段历史只有当前一轮、切点后保留的 C 区本身非常大，而前缀 B 很小，摘要后 Token 可能不下降，压缩器会按安全策略拒绝提交并保持原 history。这种情况需要依靠 `ToolResultOffloader`、`ToolResultClearer`、扩大窗口或减少输入；这是为了避免把提示词结构破坏或把体积变得更大。
4. **框架不重试已输出流式内容**：只要已经向消费者交付过任意非空增量，就不会自动重试溢出恢复；这样做牺牲了一部分恢复机会，避免用户看到重复输出。
5. **截断且带工具调用的响应**：当前 `AgentExecutionKernel` 只在 `!response.hasToolCalls()` 时走截断恢复；带工具调用的截断响应的处理不在本次恢复范围内。真实 Provider 如果采用不同截断表达，需要补充分类规则。
6. **错误识别依赖供应商返回格式**：`ContextOverflowClassifier` 优先结构化错误码/受控文本；不同 Provider 的私有错误码或非常规文案可能识别不到或需要继续补充测试样本。它故意不把 401/403/429/5xx 或网络异常当作溢出，避免误压缩。
7. **工具结果摘要截断阈值差异**：Pi 用 2000 字符；SimpleCLI 目前用 8000 字符上限，因为要兼容已有 Team 观察测试中 6000 字符工具结果仍进入摘要输入的既有行为。后续若要严格对齐 Pi，需要同步调整既有测试预期和实际工具摘要质量评估。
8. **严格 exactly-once 不成立**：框架不会重放工具，但如果重试后的模型再次主动请求同一个有副作用的工具，是否真的只执行一次取决于工具幂等设计以及模型是否重发；本次没有提供跨工具的业务幂等表。
9. **会话记忆仍是实验开关**：`SessionMemoryCompactor` 默认关闭，本次补了用量记录和截断/响应校验，但没有做真实模型上的效果对比。
10. **评测深度**：已补做 3 个场景的真实摘要模型小样本测试（GLM-5.3-Flash；主流程仍为脚本控制），但没有完成真实主模型 Agent 端到端 A/B 对比、多 Provider 真实回归、成本/延迟对比或正式 benchmark 榜单；后续获得授权后可扩展真实 Provider 的错误分类、不同窗口模型和长任务样本。

---

## 14. 借鉴 Pi 的源码位置及设计对应关系

> Pi 仓库路径均相对于只读参考项目 `D:\pailcli\pi-study`。行号来自本次源码阅读时的文件，仅作为定位参考。

| Pi 源码位置 | Pi 函数/设计 | SimpleCLI 对应实现 | 借鉴与调整说明 |
|---|---|---|---|
| `packages/coding-agent/src/core/compaction/compaction.ts:120-130` | `CompactionSettings`，默认 `reserveTokens=16384`、`keepRecentTokens=20000` | `CompactionSettings.java` | 采用相同默认值和安全含义；额外保留 SimpleCLI 旧窗口公式下限，并增加小窗口自适应，避免小模型阈值变成 0 |
| `compaction.ts:267-270` | `shouldCompact(contextTokens, contextWindow, settings)` | `CompactionSettings.triggerTokens` + `Agent.maybeCompactHistory` | 把预算判断拆成可测试的阈值计算；保留 `ContextProfile` 旧公式兼容 |
| `compaction.ts:353`、`368` | `isCutPointMessage`、`isTurnStartMessage` | `CompactionMessages` | 加入 SimpleCLI 特有消息类型：Skill 注入、runaway 提醒、LSP 诊断、预算收尾、工具图片说明；不把工具图片消息当孤立工具结果 |
| `compaction.ts:448-474` 附近、`791-813` 附近 | `findCutPoint`、`findProjectedCutPoint`、逆向累计 token | `TurnCutPointFinder.findCutPoint` | 保留“从尾部逆向累计、合法切点、尾部找不到切点退回最后合法点、无切点保留全部”的策略；去掉 Pi 的 session entry 投影层，直接在 `LlmClient.Message` 列表上实现并保证 O(n) |
| `compaction.ts:698` 附近 | `generateSummaryWithUsage` | `ConversationHistoryCompactor.summarizeHistory/ensureStructuredSummary/requestSummary` | 使用独立摘要 system prompt，校验四栏目结构；记录摘要用量并通过 `TokenUsageRecorder` 交给当前任务预算 |
| `compaction.ts:861` 附近、`1064` 附近 | `prepareCompaction`、`generateTurnPrefixSummary` | `ConversationHistoryCompactor.compactToken`、`summarizeTurnPrefix` | 采用 A/B/C 三区与双摘要；七栏目前缀摘要；仅 split turn 生成；没有历史时不额外生成空摘要 |
| `packages/coding-agent/src/core/compaction/utils.ts:95-150` | `TOOL_RESULT_MAX_CHARS=2000`、`serializeConversation`、摘要 system prompt | `ConversationHistoryCompactor.renderSummaryChunks/truncateToolResultForSummary`、摘要 system 字符串（`"你是一个对话摘要助手，只输出摘要本身，不输出元描述。"`） | 移植“工具结果截断后再给摘要模型”的思想；阈值按当前兼容性定为 8000 字符，并保留截断标记和代理对安全切片 |
| `packages/coding-agent/src/core/agent-session.ts:462` | `_overflowRecoveryAttempted` | `ContextRecoveryController`（`attempted`/`attempts`） | 每个独立任务/循环体一个控制器，成功进展或新任务复位，防止同一失败点无限重试 |
| `agent-session.ts:3278-3372` 附近 | 溢出分类、`_runAutoCompaction("overflow", willRetry)`、失败后丢弃失败 assistant 响应 | `ContextOverflowClassifier` + `ContextRecoveryController.recover` + `AgentExecutionKernel.requestModelTurnWithRecovery` | 失败响应不进入历史；强制压缩后只重试同一模型请求一次；网络/鉴权/限流不进入恢复；流式输出已交付时不重试 |
| `agent-session.ts:1054-1142` 附近 | `_refreshFinalizedContext()` | `Agent.commitRecoveryReact`、`Agent.recordViewCheckpointStrict` | 用 `view_checkpoint` 重写模型可见投影，再写压缩元数据；写失败回滚内存快照 |
| `packages/coding-agent/src/core/session-manager.ts:1304-1330` | `appendCompaction(summary, firstKeptEntryId, tokensBefore, details, usage)` | `ConversationLedger.appendEventStrict("compaction", ...)` + `view_checkpoint` | 继续 append-only JSONL；把 `firstKeptEntryId` 概念映射为 `firstKeptMessageId`；把 summary/details 拆成双摘要和完整元数据 |
| `session-manager.ts:546`、`1543` 附近 | `buildSessionProjection` | `SessionResume.rebuild` + `Agent.viewCheckpointMetadata` | 复用 SimpleCLI 已有重放/检查点投影方式，不引入 Pi 的 entry 树；支持多次压缩和旧会话兼容 |

主要参考的 Pi 测试关注点（只读阅读、未改 Pi）：切割点遇到边界消息和工具结果、摘要输入截断、溢出恢复最多一次、模型切换/取消边界、会话投影与压缩记录。SimpleCLI 对应新增了 `TurnCutPointFinderTest`、`ConversationHistoryDualSummaryTest`、`AgentContextRecoveryTest`、`ContextRecoveryControllerTest`、`CompactionSettingsTest`、`ContextUsageTrackerTest`、`SessionResumeTest` 和 `ContextCompactionOfflineEvalTest`。
