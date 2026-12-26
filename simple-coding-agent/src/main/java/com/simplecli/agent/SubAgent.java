package com.simplecli.agent;

import com.simplecli.core.AgentBudget;
import com.simplecli.core.AgentExecutionKernel;
import com.simplecli.core.ContextRecoveryDecision;
import com.simplecli.core.ContextRecoveryTrigger;
import com.simplecli.core.ToolExecutionResult;
import com.simplecli.history.ConversationLedger;
import com.simplecli.llm.LlmClient;
import com.simplecli.lsp.LspDiagnosticReport;
import com.simplecli.memory.AutoCompactionManager;
import com.simplecli.memory.CompactionReport;
import com.simplecli.memory.TokenUsageRecorder;
import com.simplecli.observability.LangfuseTelemetry;
import com.simplecli.context.CompactionReason;
import com.simplecli.context.CompactionSettings;
import com.simplecli.context.ContextProfile;
import com.simplecli.context.ContextUsageTracker;
import com.simplecli.prompt.PromptAssembler;
import com.simplecli.prompt.PromptContext;
import com.simplecli.prompt.PromptMode;
import com.simplecli.prompt.ProjectMemoryLoader;
import com.simplecli.render.ToolCallLabels;
import com.simplecli.skill.SkillIndexFormatter;
import com.simplecli.skill.SkillRegistry;
import com.simplecli.tool.LoadedSkillMessages;
import com.simplecli.tool.ToolRegistry;
import com.simplecli.tool.TurnToolPolicy;
import com.simplecli.tui.AnsiStyle;
import com.simplecli.tui.TerminalMarkdownRenderer;
import com.simplecli.image.ImageReferenceParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 子代理 - 可配置角色的轻量 Agent
 *
 * 每个 SubAgent 有独立的角色、系统提示词和对话历史，
 * 但共享 LLM 客户端和工具注册表。
 */
public class SubAgent {
    private static final Logger log = LoggerFactory.getLogger(SubAgent.class);

    private final String name;
    private final AgentRole role;
    private final LlmClient llmClient;
    private final ToolRegistry toolRegistry;
    private final List<LlmClient.Message> conversationHistory;
    private Supplier<String> externalContextSupplier = () -> "";
    private SkillRegistry skillRegistry;
    private final AutoCompactionManager autoCompactionManager;
    private ConversationLedger conversationLedger = ConversationLedger.disabled();
    private TurnToolPolicy turnToolPolicy;
    private final PromptAssembler promptAssembler = PromptAssembler.createDefault();
    private String observationActorInstanceId;
    private long observationHistoryGeneration;

    String observationActorInstanceId() {
        if (observationActorInstanceId == null) observationActorInstanceId = UUID.randomUUID().toString();
        return observationActorInstanceId;
    }

    long observationHistoryGeneration() { return observationHistoryGeneration; }

    AgentRole observationRole() { return role; }

    public SubAgent(String name, AgentRole role, LlmClient llmClient, ToolRegistry toolRegistry) {
        this.name = name;
        this.role = role;
        this.llmClient = llmClient;
        this.toolRegistry = toolRegistry;
        this.toolRegistry.setCurrentModel(llmClient.getProviderName(), llmClient.getModelName());
        this.conversationHistory = new ArrayList<>();
        this.autoCompactionManager = new AutoCompactionManager(llmClient);
        this.conversationHistory.add(LlmClient.Message.system(getSystemPrompt()));
    }

    public void setExternalContextSupplier(Supplier<String> externalContextSupplier) {
        this.externalContextSupplier = externalContextSupplier == null ? () -> "" : externalContextSupplier;
        refreshSystemPrompt();
    }

    public void setSkillRegistry(SkillRegistry skillRegistry) {
        this.skillRegistry = skillRegistry;
        refreshSystemPrompt();
    }

    public void setConversationLedger(ConversationLedger conversationLedger) {
        ConversationLedger next = conversationLedger == null
                ? ConversationLedger.disabled()
                : conversationLedger;
        if (this.conversationLedger == next) {
            return;
        }
        this.conversationLedger = next;
        if (!conversationHistory.isEmpty()) {
            this.conversationLedger.appendMessage(
                    "team", name, "session_attach", conversationHistory.get(0));
        }
    }

    public void setTurnToolPolicy(TurnToolPolicy turnToolPolicy) {
        this.turnToolPolicy = turnToolPolicy;
    }

    /**
     * 根据角色获取系统提示词
     */
    private String getSystemPrompt() {
        return promptAssembler.assemble(promptMode(), PromptContext.builder()
                .projectMemoryContext(buildProjectMemoryContext())
                .externalContext(buildExternalContext())
                .skillIndex(buildSkillIndex())
                .toolsEnabled(llmClient == null || llmClient.supportsTools())
                .build());
    }

    private PromptMode promptMode() {
        return switch (role) {
            case PLANNER -> PromptMode.TEAM_PLANNER;
            case WORKER -> PromptMode.TEAM_WORKER;
            case REVIEWER -> PromptMode.TEAM_REVIEWER;
        };
    }

    private String modelKey() {
        return llmClient == null ? "" : llmClient.getProviderName() + "/" + llmClient.getModelName();
    }

    private int effectiveTriggerTokens() {
        ContextProfile profile = toolRegistry == null ? null : toolRegistry.getContextProfile();
        if (profile == null) {
            return Integer.MAX_VALUE;
        }
        return autoCompactionManager.settings().triggerTokens(
                profile.maxContextWindow(), profile.compressionTriggerTokens());
    }

    private long estimateTeamContextTokens(ContextUsageTracker tracker) {
        int toolsTokens = 0;
        try {
            if (shouldUseTools() && llmClient.supportsTools()) {
                toolsTokens = com.simplecli.memory.MemoryEntry.estimateTokens(
                        new com.fasterxml.jackson.databind.ObjectMapper()
                                .writeValueAsString(toolRegistry.getToolDefinitions()));
            }
        } catch (Exception ignored) {
            // 工具定义估算失败时只按消息估算，不影响压缩判断。
        }
        return tracker.estimate(conversationHistory, toolsTokens,
                com.simplecli.memory.TokenBudget::estimateMessagesTokens);
    }

    private void maybeCompactHistory(PrintStream out, int iteration,
                                     AgentOrchestrator.ActivationObservation observation,
                                     ContextUsageTracker tracker, long estimatedContextTokens,
                                     TokenUsageRecorder usageRecorder) {
        ContextProfile profile = toolRegistry == null ? null : toolRegistry.getContextProfile();
        if (profile == null) return;
        int trigger = effectiveTriggerTokens();
        int beforeMessages = conversationHistory.size();
        long beforeTokens = estimatedContextTokens > 0
                ? estimatedContextTokens : estimateTeamContextTokens(tracker);
        List<LlmClient.Message> snapshot = List.copyOf(conversationHistory);
        try {
            if (observation != null) observation.compactionScope(iteration, conversationHistory,
                    trigger, autoCompactionManager.isSessionMemoryEnabled());
            AutoCompactionManager.Result result = autoCompactionManager.compactIfNeeded(
                    conversationHistory, trigger, (int) Math.min(Integer.MAX_VALUE, beforeTokens),
                    usageRecorder);
            CompactionReport report = result.report();
            boolean changed = result.clearedToolResults() > 0 || result.compacted();
            if (!changed) {
                if (report != null && report.failureReason() != null) {
                    LangfuseTelemetry.recordCompaction(CompactionReason.THRESHOLD,
                            report.strategy() == null ? "none" : report.strategy(),
                            beforeTokens, estimateTeamContextTokens(tracker), false,
                            report.durationMs(), false);
                }
                return;
            }
            tracker.invalidate();
            long afterTokens = estimateTeamContextTokens(tracker);
            if (result.clearedToolResults() > 0) {
                Map<String, Object> metadata = CompactionRecords.metadata(CompactionReason.THRESHOLD,
                        null, report, "tool_result_clearing", beforeTokens, afterTokens, 0,
                        beforeMessages, conversationHistory.size());
                metadata.put("clearedToolResults", result.clearedToolResults());
                conversationLedger.appendEventStrict("compaction", "team", name, "automatic", metadata);
                LangfuseTelemetry.recordCompaction(CompactionReason.THRESHOLD, "tool_result_clearing",
                        beforeTokens, afterTokens, false, 0L, true);
            }
            if (result.compacted()) {
                if (observation != null) observation.compacted(
                        iteration, beforeMessages, conversationHistory.size());
                String strategyName = report == null || report.strategy() == null
                        ? result.strategy().name().toLowerCase() : report.strategy();
                Map<String, Object> metadata = CompactionRecords.metadata(CompactionReason.THRESHOLD,
                        null, report, strategyName, beforeTokens, afterTokens, 0,
                        beforeMessages, conversationHistory.size());
                conversationLedger.appendEventStrict("compaction", "team", name, "automatic", metadata);
                LangfuseTelemetry.recordCompaction(CompactionReason.THRESHOLD, strategyName,
                        beforeTokens, afterTokens, report != null && report.splitTurn(),
                        report == null ? 0L : report.durationMs(), true);
                if (out != null) {
                    out.println("📦 [" + name + "] 上下文接近窗口上限，已把早期对话压缩为摘要后继续。");
                }
            }
        } catch (IOException persistenceFailure) {
            conversationHistory.clear();
            conversationHistory.addAll(snapshot);
            tracker.invalidate();
            log.warn("[{}] team compaction persistence failed; restored original messages",
                    name, persistenceFailure);
        } catch (Exception e) {
            conversationHistory.clear();
            conversationHistory.addAll(snapshot);
            tracker.invalidate();
            log.warn("[{}] conversationHistory compaction failed", name, e);
        }
    }

    private void commitRecoveryTeam(CompactionReport report, CompactionReason reason, String trigger,
                                    int contextTokensBefore, int contextTokensAfter,
                                    int attempts, int beforeMessages) throws IOException {
        String strategy = report == null || report.strategy() == null ? "none" : report.strategy();
        Map<String, Object> metadata = CompactionRecords.metadata(reason, trigger, report, strategy,
                contextTokensBefore, contextTokensAfter, attempts, beforeMessages,
                conversationHistory.size());
        conversationLedger.appendEventStrict("compaction", "team", name, "overflow_recovery", metadata);
    }

    private String buildSkillIndex() {
        if (skillRegistry == null) return "";
        try {
            return SkillIndexFormatter.format(skillRegistry.enabledSkills());
        } catch (Exception e) {
            log.warn("[{}] failed to build skill index", name, e);
            return "";
        }
    }

    /** load_skill 成功后，同一任务的下一次 LLM 请求前就把 Skill 正文追加进历史。 */
    private void appendLoadedSkillMessage(String skills) {
        if (!skills.isEmpty()) {
            appendConversationMessage(LlmClient.Message.user(skills), "skill_injection");
        }
    }

    private void refreshSystemPrompt() {
        if (!conversationHistory.isEmpty()) {
            LlmClient.Message systemMessage = LlmClient.Message.system(getSystemPrompt());
            conversationHistory.set(0, systemMessage);
            conversationLedger.appendMessage(
                    "team", name, "system_prompt_refresh", systemMessage);
        }
    }

    private String buildExternalContext() {
        if (!toolRegistry.getContextProfile().mcpResourceIndexEnabled()) {
            return "";
        }
        try {
            String context = externalContextSupplier.get();
            return context == null ? "" : context.trim();
        } catch (Exception e) {
            log.warn("[{}] failed to build external context", name, e);
            return "";
        }
    }

    private String buildProjectMemoryContext() {
        try {
            return ProjectMemoryLoader.createDefault(Path.of(toolRegistry.getProjectPath())).loadForPrompt();
        } catch (Exception e) {
            log.warn("[{}] failed to load SIMPLECLI.md project memory", name, e);
            return "";
        }
    }

    /**
     * 执行任务，返回结果消息（默认输出到 System.out）
     */
    public AgentMessage execute(AgentMessage task) {
        return execute(task, System.out);
    }

    /**
     * 执行任务并将流式输出写入指定 PrintStream。并发执行时为每个步骤传入独立的 PrintStream，
     * 避免多个 Agent 同时写入 System.out 造成输出交错。
     */
    public AgentMessage execute(AgentMessage task, PrintStream out) {
        return execute(task, out, null);
    }

    AgentMessage execute(AgentMessage task, PrintStream out,
                          AgentOrchestrator.ActivationObservation observation) {
        TurnToolPolicy activeToolPolicy = turnToolPolicy == null
                ? TurnToolPolicy.forExplicitTask(
                        task.content(),
                        toolRegistry.isSharedBrowserSession(),
                        toolRegistry.hasAgentOwnedCurrentBrowserPage())
                : turnToolPolicy.fork();
        try {
            return executeWithPolicy(task, out, activeToolPolicy, observation);
        } finally {
            activeToolPolicy.releaseBrowserLease();
        }
    }

    /** Caller-owned branch policy; the same instance may span reviewer retries. */
    AgentMessage executeWithPolicy(AgentMessage task, PrintStream out,
                                   TurnToolPolicy activeToolPolicy) {
        return executeWithPolicy(task, out, activeToolPolicy, null);
    }

    private AgentMessage executeWithPolicy(AgentMessage task, PrintStream out,
                                           TurnToolPolicy activeToolPolicy,
                                           AgentOrchestrator.ActivationObservation observation) {
        if (observation != null) observation.entered(conversationHistory.size());
        AgentMessage result = null;
        Throwable failure = null;
        try {
            result = executeObserved(task, out, activeToolPolicy, observation);
            return result;
        } catch (RuntimeException | Error e) {
            failure = e;
            throw e;
        } finally {
            if (observation != null) observation.exited(result, failure);
        }
    }

    private AgentMessage executeObserved(AgentMessage task, PrintStream out,
                                          TurnToolPolicy activeToolPolicy,
                                          AgentOrchestrator.ActivationObservation observation) {
        log.info("[{}] executing task from {}: type={}", name, task.fromAgent(), task.type());
        Objects.requireNonNull(activeToolPolicy, "activeToolPolicy");
        pruneHistoricalImagePayloads();
        refreshSystemPrompt();
        String taskContent = task.content();

        // 将任务注入对话
        appendConversationMessage(ImageReferenceParser.userMessage(
                taskContent,
                Path.of(toolRegistry.getProjectPath())), "task_input");
        if (observation != null) observation.inputPrepared(
                conversationHistory.size() - 1, conversationHistory.get(conversationHistory.size() - 1));

        // 与 Agent.java 对称：主退出条件 = LLM 自决，默认不限制轮数；budget 只承担安全阀职责。
        // 每个任务一个循环体，独占预算、流式渲染、部分结果累积；IO 失败转成 ERROR 消息
        // 是 Worker 自己的策略，所以在这里 catch。
        WorkerLoopBody loop = new WorkerLoopBody(activeToolPolicy, observation, out);
        try {
            return AgentExecutionKernel.runLoop(llmClient, conversationHistory, loop.streamRenderer,
                    loop.budget, log, "sub-agent name=" + name + " role=" + role, loop);
        } catch (IOException e) {
            if (com.simplecli.ai.runtime.CancellationContext.isCancelled()) {
                loop.streamRenderer.finish();
                return cancelledResult(loop.partialToolResults, loop.streamRenderer);
            }
            log.error("[{}] LLM call failed", name, e);
            loop.streamRenderer.finish();
            String partial = (loop.partialToolResults.toString() + loop.streamRenderer.currentContent).trim();
            return AgentMessage.error(name, role, "LLM 调用失败: " + e.getMessage()
                    + (partial.isBlank() ? "" : "\n已取得的部分结果（不代表任务完成）：\n" + partial));
        }
    }

    /**
     * Team Worker 在共享循环里的各阶段动作（次序由 {@link AgentExecutionKernel#runLoop} 负责）。
     * 实例是一个任务独占的：预算、流式渲染、部分结果累积都不跨任务复用。
     */
    private final class WorkerLoopBody implements AgentExecutionKernel.LoopBody<AgentMessage> {
        final SubAgentStreamRenderer streamRenderer;
        final AgentBudget budget = AgentBudget.fromSystemProperties();
        private final RunawayGuard runawayGuard = new RunawayGuard();
        private final StringBuilder partialToolResults = new StringBuilder();
        private final ContextUsageTracker usageTracker = new ContextUsageTracker();
        private final ContextRecoveryController recoveryController = new ContextRecoveryController();
        private final ContextRecoveryController.RecoveryHost recoveryHost =
                new ContextRecoveryController.RecoveryHost() {
                    @Override
                    public List<LlmClient.Message> history() {
                        return conversationHistory;
                    }

                    @Override
                    public CompactionSettings settings() {
                        return autoCompactionManager.settings();
                    }

                    @Override
                    public String modelKey() {
                        return SubAgent.this.modelKey();
                    }

                    @Override
                    public int estimateContextTokens() {
                        return (int) Math.min(Integer.MAX_VALUE, estimateTeamContextTokens(usageTracker));
                    }

                    @Override
                    public int triggerTokens() {
                        return effectiveTriggerTokens();
                    }

                    @Override
                    public AutoCompactionManager compactionManager() {
                        return autoCompactionManager;
                    }

                    @Override
                    public TokenUsageRecorder tokenUsageRecorder() {
                        return budget::recordTokens;
                    }

                    @Override
                    public void invalidateUsage() {
                        usageTracker.invalidate();
                    }

                    @Override
                    public void commitRecovery(CompactionReport report, CompactionReason reason,
                                               String trigger, int contextTokensBefore,
                                               int contextTokensAfter, int attempts,
                                               int beforeMessages) throws IOException {
                        commitRecoveryTeam(report, reason, trigger, contextTokensBefore,
                                contextTokensAfter, attempts, beforeMessages);
                    }

                    @Override
                    public void prepareRetry() {
                        streamRenderer.resetBetweenIterations();
                    }
                };
        private final TurnToolPolicy activeToolPolicy;
        private final AgentOrchestrator.ActivationObservation observation;
        private final PrintStream out;
        private TurnToolPolicy.ToolExposure exposure;

        WorkerLoopBody(TurnToolPolicy activeToolPolicy, AgentOrchestrator.ActivationObservation observation,
                       PrintStream out) {
            this.activeToolPolicy = activeToolPolicy;
            this.observation = observation;
            this.out = out;
            this.streamRenderer = new SubAgentStreamRenderer(name, role, out);
            this.recoveryController.onNewTask(SubAgent.this.modelKey());
        }

        @Override
        public AgentExecutionKernel.IterationPreparation prepareIteration(int iteration) {
            // 调 LLM 前评估 conversationHistory 是否接近 window 上限；超阈值压缩早期消息为摘要。
            injectPendingLspDiagnostics(out);
            long estimatedContext = estimateTeamContextTokens(usageTracker);
            maybeCompactHistory(out, iteration, observation, usageTracker, estimatedContext,
                    budget::recordTokens);

            List<LlmClient.Tool> toolDefinitions = shouldUseTools() && llmClient.supportsTools()
                    ? toolRegistry.getToolDefinitions()
                    : null;
            exposure = activeToolPolicy.expose(toolDefinitions);
            return new AgentExecutionKernel.IterationPreparation(
                    exposure.definitions(),
                    invocations -> activeToolPolicy.execute(toolRegistry, invocations, exposure));
        }

        @Override
        public AgentMessage budgetExhausted(AgentBudget.ExitReason exitReason) {
            if (observation != null) observation.partial(budget.iteration(), exitReason.name());
            return finalizePartialResult(exitReason, budget, streamRenderer, out);
        }

        @Override
        public AgentMessage cancelledBeforeIteration() {
            if (observation != null) observation.partial(budget.iteration(), "CANCELLED");
            streamRenderer.finish();
            return cancelledResult(partialToolResults, streamRenderer);
        }

        @Override
        public AgentMessage cancelledDuringModelTurn() {
            if (observation != null) observation.partial(budget.iteration(), "CANCELLED");
            streamRenderer.finish();
            return cancelledResult(partialToolResults, streamRenderer);
        }

        @Override
        public void modelTurnAccepted(int iteration, LlmClient.ChatResponse response) {
            recoveryController.onModelTurnAccepted();
        }

        @Override
        public ContextRecoveryDecision recoverFromModelFailure(int iteration,
                                                               ContextRecoveryTrigger trigger,
                                                               IOException failure) {
            return recoveryController.recover(trigger, failure, recoveryHost);
        }

        @Override
        public AgentMessage finalResponse(int iteration, LlmClient.ChatResponse response) {
            conversationHistory.add(LlmClient.Message.assistant(response.content()));
            usageTracker.record(conversationHistory, response, SubAgent.this.modelKey());
            conversationLedger.appendMessage(
                    "team",
                    name,
                    "llm_response",
                    LlmClient.Message.assistant(
                            response.reasoningContent(),
                            response.content()));

            streamRenderer.finish();
            if (llmClient.looksLikeUnexecutedToolCall(response.content())) {
                out.println(AnsiStyle.subtle(Agent.UNEXECUTED_TOOL_CALL_NOTICE));
            }

            return AgentMessage.result(name, role, response.content());
        }

        @Override
        public void beforeToolExecution(int iteration, LlmClient.ChatResponse response) {
            printToolCalls(out,
                    activeToolPolicy.visibleToolCalls(response.toolCalls(), exposure));
            appendConversationMessage(LlmClient.Message.assistant(
                    response.reasoningContent(),
                    response.content(),
                    response.toolCalls()
            ), "llm_response");
            usageTracker.record(conversationHistory, response, SubAgent.this.modelKey());

            // 在工具执行前 flush 并重置流式渲染器：TerminalMarkdownRenderer 按换行 flush，
            // 没有换行的 pending 内容会被 HITL 提示"跨过"导致标题错位。
            streamRenderer.resetBetweenIterations();

            for (LlmClient.ToolCall toolCall : response.toolCalls()) {
                String toolName = toolCall.function().name();
                log.info("[{}] scheduling tool: {}", name, toolName);
                log.debug("[{}] tool args [{}]: {}", name, toolName, toolCall.function().arguments());
            }
            if (response.toolCalls().size() > 1) {
                log.info("[{}] executing {} tool calls in parallel", name, response.toolCalls().size());
            }
        }

        @Override
        public void afterToolExecution(int iteration, List<ToolExecutionResult> toolResults) {
            LoadedSkillMessages.Injection skills = LoadedSkillMessages.prepare(
                    toolResults,
                    toolRegistry.getSkillRegistry(),
                    conversationHistory);
            List<ToolExecutionResult> executedResults = skills.results();
            if (observation != null) observation.tools(budget.iteration(), executedResults);
            for (ToolExecutionResult toolResult : executedResults) {
                partialToolResults.append(toolResult.result()).append('\n');
                appendConversationMessage(ToolResultMessages.toolText(toolResult), "tool_execution");
            }
            for (LlmClient.Message image : ToolResultMessages.imageMessages(executedResults)) {
                appendConversationMessage(image, "image_tool_result");
            }
            appendLoadedSkillMessage(skills.message());
            runawayGuard.observe(executedResults).ifPresent(reminder -> {
                appendConversationMessage(LlmClient.Message.user(reminder), "runaway_reminder");
                out.println(AnsiStyle.subtle("  ↻ [" + name + "] 检测到重复的工具调用，已提醒模型换个思路"));
            });
        }
    }

    private AgentMessage cancelledResult(StringBuilder partialTools, SubAgentStreamRenderer renderer) {
        String partial = partialTools.toString() + renderer.currentContent;
        String content = "⏹️ 子代理任务已取消。" + (partial.isBlank() ? ""
                : "\n已取得的部分结果（不代表任务完成）：\n" + partial);
        appendConversationMessage(LlmClient.Message.assistant(content), "cancelled_partial_result");
        return AgentMessage.execution(name, role, new ExecutionOutcome(ExecutionOutcome.Reason.CANCELLED, content));
    }

    /** 命中显式预算后禁用工具并执行一次最佳努力收尾，保留已经完成的工作。 */
    private AgentMessage finalizePartialResult(
            AgentBudget.ExitReason exitReason,
            AgentBudget budget,
            SubAgentStreamRenderer streamRenderer,
            PrintStream out) {
        String description = budget.describeExit(exitReason);
        log.warn("[{}] run exhausted budget: reason={}, iteration={}, tokens={}/{}",
                name, exitReason, budget.iteration(),
                budget.totalInputTokens() + budget.totalOutputTokens(), budget.tokenBudget());

        appendConversationMessage(
                LlmClient.Message.user(budget.finalizationInstruction(exitReason)),
                "budget_finalization");
        out.println(AnsiStyle.section("⚠️ [" + name + "] 执行预算已触发，正在整理部分结果"));

        try {
            LlmClient.ChatResponse response = AgentExecutionKernel.requestFinalizationTurn(
                    llmClient,
                    conversationHistory,
                    streamRenderer, budget, log, "Team worker " + name + " budget finalization");
            String content = response.content() == null ? "" : response.content().trim();
            String partialResult = formatPartialResult(description, content);
            conversationHistory.add(LlmClient.Message.assistant(partialResult));
            conversationLedger.appendMessage(
                    "team",
                    name,
                    "budget_finalization_response",
                    LlmClient.Message.assistant(response.reasoningContent(), partialResult));
            streamRenderer.finish();
            return AgentMessage.execution(name, role, ExecutionOutcome.budgetExhausted(exitReason, partialResult));
        } catch (IOException e) {
            log.error("[{}] LLM finalization call failed after budget exhaustion", name, e);
            streamRenderer.finish();
            return AgentMessage.execution(name, role, ExecutionOutcome.budgetExhausted(
                    exitReason, formatPartialResult(description, "收尾调用失败：" + e.getMessage())));
        }
    }

    private String formatPartialResult(String description, String content) {
        String heading = "⚠️ 部分完成（" + description + "）";
        return content == null || content.isBlank() ? heading : heading + "\n\n" + content;
    }

    /**
     * 执行任务（带上下文注入），用于 Worker 接收额外上下文
     */
    public AgentMessage executeWithContext(AgentMessage task, String context) {
        return executeWithContext(task, context, System.out);
    }

    public AgentMessage executeWithContext(AgentMessage task, String context, PrintStream out) {
        TurnToolPolicy activeToolPolicy = turnToolPolicy == null
                ? TurnToolPolicy.forExplicitTask(
                        task.content(),
                        toolRegistry.isSharedBrowserSession(),
                        toolRegistry.hasAgentOwnedCurrentBrowserPage())
                : turnToolPolicy.fork();
        try {
            return executeWithContext(task, context, out, activeToolPolicy);
        } finally {
            activeToolPolicy.releaseBrowserLease();
        }
    }

    AgentMessage executeWithContext(AgentMessage task, String context, PrintStream out,
                                    TurnToolPolicy activeToolPolicy) {
        return executeWithContext(task, context, out, activeToolPolicy, null);
    }

    AgentMessage executeWithContext(AgentMessage task, String context, PrintStream out,
                                    TurnToolPolicy activeToolPolicy,
                                    AgentOrchestrator.ActivationObservation observation) {
        String enrichedContent = task.content();
        if (context != null && !context.isEmpty()) {
            enrichedContent = context + "\n\n当前任务：" + task.content();
        }
        AgentMessage enrichedTask = new AgentMessage(task.fromAgent(), task.fromRole(),
                enrichedContent, task.type());
        return executeWithPolicy(enrichedTask, out, activeToolPolicy, observation);
    }

    /**
     * 检查结果（Reviewer 专用）
     */
    public AgentMessage review(String originalTask, String executionResult) {
        return review(originalTask, executionResult, System.out);
    }

    public AgentMessage review(String originalTask, String executionResult, PrintStream out) {
        return review(originalTask, executionResult, out, null);
    }

    AgentMessage review(String originalTask, String executionResult, PrintStream out,
                         AgentOrchestrator.ActivationObservation observation) {
        String reviewInput = "原始任务：" + originalTask + "\n\n执行结果：\n" + executionResult;
        AgentMessage reviewTask = AgentMessage.task("orchestrator", reviewInput);
        return execute(reviewTask, out, observation);
    }

    /**
     * 清空对话历史（保留系统提示词），用于处理下一个独立任务
     */
    public void clearHistory() {
        autoCompactionManager.clear(conversationHistory);
        LlmClient.Message systemMsg = conversationHistory.get(0);
        conversationLedger.appendEvent(
                "history_clear",
                "team",
                name,
                "task_boundary",
                Map.of("discardedViewMessages", Math.max(0, conversationHistory.size() - 1)));
        conversationHistory.clear();
        conversationHistory.add(systemMsg);
        observationHistoryGeneration++;
    }

    private void pruneHistoricalImagePayloads() {
        int messageCount = 0;
        int imageCount = 0;
        for (int i = 0; i < conversationHistory.size(); i++) {
            LlmClient.Message message = conversationHistory.get(i);
            int images = message.imagePartCount();
            if (images <= 0) {
                continue;
            }
            conversationHistory.set(i, message.withoutImageContent());
            messageCount++;
            imageCount += images;
        }
        if (imageCount > 0) {
            conversationLedger.appendEvent(
                    "view_image_prune",
                    "team",
                    name,
                    "before_next_task",
                    Map.of("messages", messageCount, "images", imageCount));
            log.info("[{}] pruned historical image payloads before sub-agent turn: messages={}, images={}",
                    name, messageCount, imageCount);
        }
    }

    /**
     * 只有执行者需要工具；规划者和检查者都只输出分析结果。
     */
    private boolean shouldUseTools() {
        return role == AgentRole.WORKER;
    }

    private void injectPendingLspDiagnostics(PrintStream out) {
        LspDiagnosticReport report = toolRegistry.flushPendingLspDiagnostics();
        if (report == null || report.isEmpty()) {
            return;
        }
        appendConversationMessage(
                LlmClient.Message.user(report.promptText()),
                "lsp_diagnostics");
        out.println(report.displayText());
        log.info("[{}] injected LSP diagnostics into sub-agent conversation", name);
    }

    private void appendConversationMessage(LlmClient.Message message, String source) {
        conversationHistory.add(message);
        conversationLedger.appendMessage("team", name, source, message);
    }

    private static void printToolCalls(PrintStream out, List<LlmClient.ToolCall> toolCalls) {
        for (String line : ToolCallLabels.groupedDetailLines(ToolCallLabels.groupByName(toolCalls))) {
            out.println(line);
        }
    }

    public String getName() {
        return name;
    }

    public AgentRole getRole() {
        return role;
    }

    /**
     * SubAgent 流式渲染器，分区展示 reasoning_content 与 content。
     *
     * 与 {@link com.simplecli.agent.Agent.StreamRenderer} 使用同一策略应对
     * "content 开始后又追加 reasoning"的场景：迟到的 reasoning 会被累积到 lateReasoning，
     * 在 finish() 时以"🧠 补充思考"独立展示，避免混入结果区。
     */
    private static final class SubAgentStreamRenderer implements LlmClient.StreamListener {
        private final StringBuilder currentContent = new StringBuilder();
        private final String agentName;
        private final AgentRole role;
        private final PrintStream out;
        private final StringBuilder pendingReasoning = new StringBuilder();
        private final StringBuilder lateReasoning = new StringBuilder();
        private TerminalMarkdownRenderer reasoningRenderer;
        private TerminalMarkdownRenderer contentRenderer;
        private boolean reasoningStarted;
        private boolean contentStarted;
        private boolean streamedOutput;

        private SubAgentStreamRenderer(String agentName, AgentRole role, PrintStream out) {
            this.agentName = agentName;
            this.role = role;
            this.out = out;
        }

        @Override
        public void onReasoningDelta(String delta) {
            if (delta == null || delta.isEmpty()) {
                return;
            }
            if (contentStarted) {
                lateReasoning.append(delta);
                return;
            }
            if (!reasoningStarted) {
                pendingReasoning.append(delta);
                if (pendingReasoning.toString().isBlank()) {
                    return;
                }
                out.println(AnsiStyle.heading("🧠 " + reasoningLabel() + " [" + agentName + "]"));
                reasoningRenderer = new TerminalMarkdownRenderer(out);
                reasoningRenderer.append(pendingReasoning.toString());
                pendingReasoning.setLength(0);
                reasoningStarted = true;
                streamedOutput = true;
            } else {
                reasoningRenderer.append(delta);
            }
            out.flush();
        }

        @Override
        public void onContentDelta(String delta) {
            if (delta == null || delta.isEmpty()) {
                return;
            }
            currentContent.append(delta);
            if (!contentStarted) {
                if (reasoningStarted && reasoningRenderer != null) {
                    reasoningRenderer.finish();
                    out.println();
                } else if (pendingReasoning.length() > 0 && !pendingReasoning.toString().isBlank()) {
                    // 实质 reasoning 尚未流出就被 content 打断：先补打思考过程再切到结果
                    out.println(AnsiStyle.heading("🧠 " + reasoningLabel() + " [" + agentName + "]"));
                    TerminalMarkdownRenderer r = new TerminalMarkdownRenderer(out);
                    r.append(pendingReasoning.toString());
                    r.finish();
                    out.println();
                    pendingReasoning.setLength(0);
                    reasoningStarted = true;
                }
                out.println(AnsiStyle.section("🤖 " + contentLabel() + " [" + agentName + "]"));
                contentRenderer = new TerminalMarkdownRenderer(out);
                contentStarted = true;
                streamedOutput = true;
            }
            contentRenderer.append(delta);
            out.flush();
        }

        private String reasoningLabel() {
            return switch (role) {
                case PLANNER -> "规划思考";
                case WORKER -> "执行思考";
                case REVIEWER -> "审查思考";
            };
        }

        private String contentLabel() {
            // 故意区分：PLANNER/REVIEWER 不调用工具，content 一定是最终输出，用"结果"；
            // WORKER 可能在 tool_calls 前先 narrate，用"输出"避免"结果"暗示已经完成。
            return switch (role) {
                case PLANNER -> "规划结果";
                case WORKER -> "执行输出";
                case REVIEWER -> "审查结果";
            };
        }

        /**
         * 在两次迭代（通常是 tool-call 分支）之间调用：收尾当前渲染器并重置状态，
         * 让下一轮迭代的 reasoning/content 能重新打印各自的标题。
         */
        private void resetBetweenIterations() {
            currentContent.setLength(0);
            if (reasoningRenderer != null) {
                reasoningRenderer.finish();
                reasoningRenderer = null;
            }
            if (contentRenderer != null) {
                contentRenderer.finish();
                contentRenderer = null;
            }
            String late = lateReasoning.toString().trim();
            if (!late.isEmpty()) {
                out.println();
                out.println(AnsiStyle.heading("🧠 补充思考 [" + agentName + "]"));
                TerminalMarkdownRenderer r = new TerminalMarkdownRenderer(out);
                r.append(late);
                r.finish();
                lateReasoning.setLength(0);
                streamedOutput = true;
            }
            pendingReasoning.setLength(0);
            reasoningStarted = false;
            contentStarted = false;
            if (streamedOutput) {
                out.println();
            }
        }

        private void finish() {
            if (reasoningRenderer != null) {
                reasoningRenderer.finish();
            }
            if (contentRenderer != null) {
                contentRenderer.finish();
            }
            String late = lateReasoning.toString().trim();
            if (!late.isEmpty()) {
                out.println();
                out.println(AnsiStyle.heading("🧠 补充思考 [" + agentName + "]"));
                TerminalMarkdownRenderer r = new TerminalMarkdownRenderer(out);
                r.append(late);
                r.finish();
                lateReasoning.setLength(0);
                streamedOutput = true;
            }
            if (streamedOutput) {
                out.println("\n");
            }
        }
    }
}
