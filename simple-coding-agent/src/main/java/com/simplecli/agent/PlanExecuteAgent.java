package com.simplecli.agent;
import com.simplecli.core.AgentBudget;
import com.simplecli.core.AgentExecutionKernel;
import com.simplecli.core.ContextRecoveryDecision;
import com.simplecli.core.ContextRecoveryTrigger;
import com.simplecli.core.ToolExecutionResult;
import com.simplecli.observability.LangfuseTelemetry;

import com.simplecli.context.CompactionReason;
import com.simplecli.context.CompactionSettings;
import com.simplecli.context.ContextUsageTracker;
import com.simplecli.history.ConversationLedger;
import com.simplecli.llm.LlmClient;
import com.simplecli.lsp.LspDiagnosticReport;
import com.simplecli.memory.AutoCompactionManager;
import com.simplecli.memory.CompactionReport;
import com.simplecli.memory.MemoryManager;
import com.simplecli.memory.TokenUsageRecorder;
import com.simplecli.plan.*;
import com.simplecli.prompt.PromptAssembler;
import com.simplecli.prompt.PromptContext;
import com.simplecli.prompt.PromptMode;
import com.simplecli.prompt.ProjectMemoryLoader;
import com.simplecli.render.ToolCallLabels;
import com.simplecli.ai.runtime.CancellationContext;
import com.simplecli.skill.SkillIndexFormatter;
import com.simplecli.skill.SkillRegistry;
import com.simplecli.tui.AnsiStyle;
import com.simplecli.tool.LoadedSkillMessages;
import com.simplecli.tool.ToolRegistry;
import com.simplecli.tool.TurnToolPolicy;
import com.simplecli.tui.TerminalMarkdownRenderer;
import com.simplecli.image.ImageReferenceParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Plan-and-Execute Agent - 先规划后执行
 */
public class PlanExecuteAgent {
    private static final Logger log = LoggerFactory.getLogger(PlanExecuteAgent.class);
    /** 完成度低于一半时的失败最多触发几次重新规划；达到上限后停止执行剩余任务。 */
    static final String MAX_REPLANS_PROPERTY = "simplecli.plan.max.replans";
    static final String MAX_REPLANS_ENV = "SIMPLECLI_PLAN_MAX_REPLANS";
    static final int DEFAULT_MAX_REPLANS = 2;
    private static final String CANCELLED_PLAN_MESSAGE = "⏹️ 已取消当前计划执行。";
    private record PlanRunOutcome(ExecutionOutcome outcome, boolean persistAssistantMessage,
                                  boolean autoExtractEligible) {
        String result() { return outcome.displayContent(); }
        static PlanRunOutcome executed(ExecutionOutcome outcome) {
            return new PlanRunOutcome(outcome, true, outcome.completed());
        }

        static PlanRunOutcome canceled(String result) {
            return new PlanRunOutcome(new ExecutionOutcome(ExecutionOutcome.Reason.CANCELLED, result), false, false);
        }

        static PlanRunOutcome failed(String result) {
            return new PlanRunOutcome(new ExecutionOutcome(ExecutionOutcome.Reason.EXECUTION_ERROR, result), true, false);
        }
    }

    private record TaskRunResult(ExecutionOutcome outcome, boolean streamedOutput,
                                 TurnToolPolicy.TrustedUrlContext trustedUrls) {
        String result() { return outcome.content(); }

        static TaskRunResult of(String result, boolean streamedOutput, TurnToolPolicy policy) {
            return of(ExecutionOutcome.completed(result), streamedOutput, policy);
        }

        static TaskRunResult of(ExecutionOutcome outcome, boolean streamedOutput, TurnToolPolicy policy) {
            return new TaskRunResult(outcome, streamedOutput, policy.trustedUrlContext());
        }
    }

    private record TaskExecutionResult(Task task, ExecutionOutcome outcome, boolean streamedOutput,
                                       TurnToolPolicy.TrustedUrlContext trustedUrls, Exception error) {
        String result() { return outcome.content(); }

        static TaskExecutionResult returned(Task task, TaskRunResult taskRunResult) {
            return new TaskExecutionResult(task, taskRunResult.outcome(), taskRunResult.streamedOutput(),
                    taskRunResult.trustedUrls(), null);
        }

        static TaskExecutionResult failure(Task task, Exception error) {
            return new TaskExecutionResult(task, new ExecutionOutcome(
                    error instanceof IOException ? ExecutionOutcome.Reason.MODEL_ERROR
                            : ExecutionOutcome.Reason.EXECUTION_ERROR, null), false, null, error);
        }

        boolean failed() {
            return error != null;
        }
    }

    public interface PlanReviewHandler {
        PlanReviewDecision review(String goal, ExecutionPlan plan);
    }

    public enum PlanReviewAction {
        EXECUTE,
        SUPPLEMENT,
        CANCEL
    }

    public record PlanReviewDecision(PlanReviewAction action, String feedback) {
        public static PlanReviewDecision execute() {
            return new PlanReviewDecision(PlanReviewAction.EXECUTE, null);
        }

        public static PlanReviewDecision supplement(String feedback) {
            return new PlanReviewDecision(PlanReviewAction.SUPPLEMENT, feedback);
        }

        public static PlanReviewDecision cancel() {
            return new PlanReviewDecision(PlanReviewAction.CANCEL, null);
        }
    }

    private final LlmClient llmClient;
    private final ToolRegistry toolRegistry;
    private final Planner planner;
    private final PlanReviewHandler reviewHandler;
    private final MemoryManager memoryManager;
    private final AutoCompactionManager autoCompactionManager;
    private final PrintStream out;
    private ConversationLedger conversationLedger = ConversationLedger.disabled();
    private Supplier<String> externalContextSupplier = () -> "";
    private SkillRegistry skillRegistry;
    private TurnToolPolicy turnToolPolicy = TurnToolPolicy.forExplicitTask("");
    private String submittedPolicyInput = "";
    private volatile PlanExecutionObserver executionObserver;
    private final AtomicLong executionObservationFailures = new AtomicLong();
    private final PromptAssembler promptAssembler = PromptAssembler.createDefault();

    public PlanExecuteAgent(LlmClient llmClient) {
        this(llmClient, (goal, plan) -> PlanReviewDecision.execute());
    }

    public PlanExecuteAgent(LlmClient llmClient, PlanReviewHandler reviewHandler) {
        this(llmClient, new ToolRegistry(), null, null, reviewHandler);
    }

    public PlanExecuteAgent(LlmClient llmClient, ToolRegistry toolRegistry,
                            MemoryManager memoryManager, PlanReviewHandler reviewHandler) {
        this(llmClient, toolRegistry, null, memoryManager, reviewHandler);
    }

    public PlanExecuteAgent(LlmClient llmClient, ToolRegistry toolRegistry,
                            MemoryManager memoryManager, PlanReviewHandler reviewHandler,
                            PrintStream out) {
        this(llmClient, toolRegistry, null, memoryManager, reviewHandler, out);
    }

    PlanExecuteAgent(LlmClient llmClient, ToolRegistry toolRegistry, Planner planner,
                     MemoryManager memoryManager, PlanReviewHandler reviewHandler) {
        this(llmClient, toolRegistry, planner, memoryManager, reviewHandler, null);
    }

    PlanExecuteAgent(LlmClient llmClient, ToolRegistry toolRegistry, Planner planner,
                     MemoryManager memoryManager, PlanReviewHandler reviewHandler, PrintStream out) {
        this.llmClient = llmClient;
        this.toolRegistry = toolRegistry != null ? toolRegistry : new ToolRegistry();
        this.out = out == null ? deferredSystemOut() : out;
        this.planner = planner != null ? planner : new Planner(llmClient, this.out);
        this.reviewHandler = reviewHandler == null ? (goal, plan) -> PlanReviewDecision.execute() : reviewHandler;
        this.memoryManager = memoryManager != null ? memoryManager : new MemoryManager(llmClient);
        this.autoCompactionManager = new AutoCompactionManager(llmClient);
        this.toolRegistry.setContextProfile(this.memoryManager.getContextProfile());
        this.toolRegistry.setCurrentModel(llmClient.getProviderName(), llmClient.getModelName());
        this.memoryManager.setProjectPath(this.toolRegistry.getProjectPath());
        this.memoryManager.setExternalContextTracker(this.toolRegistry.getExternalContextTracker());
        this.toolRegistry.setMemoryWriter((fact, scope, replaceId, keepBoth) ->
                this.memoryManager.storeFact(fact, scope, replaceId, keepBoth).describe());
        this.planner.setProjectMemorySupplier(this::buildProjectMemoryContext);
    }

    private static PrintStream deferredSystemOut() {
        return new PrintStream(new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                System.out.write(b);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                System.out.write(b, off, len);
            }

            @Override
            public void flush() throws IOException {
                System.out.flush();
            }
        }, true, StandardCharsets.UTF_8);
    }

    public void setExternalContextSupplier(Supplier<String> externalContextSupplier) {
        this.externalContextSupplier = externalContextSupplier == null ? () -> "" : externalContextSupplier;
    }

    public void setSkillRegistry(SkillRegistry skillRegistry) {
        this.skillRegistry = skillRegistry;
    }

    public void setConversationLedger(ConversationLedger conversationLedger) {
        this.conversationLedger = conversationLedger == null
                ? ConversationLedger.disabled()
                : conversationLedger;
        this.planner.setConversationLedger(this.conversationLedger);
    }

    ConversationLedger getConversationLedger() {
        return conversationLedger;
    }

    /** Opt-in only; callbacks are captured per executed plan, including each replan. */
    public void setExecutionObserver(PlanExecutionObserver observer) {
        this.executionObserver = observer;
    }

    /** Cumulative sink failures. A benchmark caller must reject incomplete observation evidence. */
    public long getExecutionObservationFailures() {
        return executionObservationFailures.get();
    }

    private final class PlanObservation {
        private final PlanExecutionObserver observer;
        private final String executionId;
        private final long originNanos;
        private final AtomicBoolean failed = new AtomicBoolean();
        private final TaskAcceptance acceptance;

        private PlanObservation(PlanExecutionObserver observer, TaskAcceptance acceptance) {
            this.observer = observer;
            this.acceptance = acceptance;
            this.executionId = observer == null ? null : UUID.randomUUID().toString();
            this.originNanos = observer == null ? 0 : System.nanoTime();
        }

        private long now() {
            return observer == null ? 0 : System.nanoTime() - originNanos;
        }

        private void emit(Supplier<PlanExecutionObserver.Event> event) {
            if (observer == null || failed.get()) {
                return;
            }
            try {
                observer.onEvent(event.get());
            } catch (RuntimeException e) {
                if (failed.compareAndSet(false, true)) {
                    executionObservationFailures.incrementAndGet();
                    // Do not log exception text: an observer may include sensitive payloads in it.
                    log.warn("Plan execution observer failed; observation is incomplete ({})",
                            e.getClass().getName());
                }
            }
        }
    }

    private String modelKey() {
        return llmClient == null ? "" : llmClient.getProviderName() + "/" + llmClient.getModelName();
    }

    private int effectiveTriggerTokens() {
        com.simplecli.context.ContextProfile profile = memoryManager.getContextProfile();
        return autoCompactionManager.settings().triggerTokens(
                profile.maxContextWindow(), profile.compressionTriggerTokens());
    }

    private long estimatePlanContextTokens(List<LlmClient.Message> messages, ContextUsageTracker tracker) {
        int toolsTokens = 0;
        try {
            toolsTokens = com.simplecli.memory.MemoryEntry.estimateTokens(
                    new com.fasterxml.jackson.databind.ObjectMapper()
                            .writeValueAsString(toolRegistry.getToolDefinitions()));
        } catch (Exception ignored) {
            // 工具定义估算失败时只按消息估算，不影响压缩判断。
        }
        return tracker.estimate(messages, toolsTokens,
                com.simplecli.memory.TokenBudget::estimateMessagesTokens);
    }

    private void maybeCompactHistory(List<LlmClient.Message> messages, PrintStream out, String actor,
                                     ContextUsageTracker tracker, long estimatedContextTokens,
                                     TokenUsageRecorder usageRecorder) {
        int trigger = effectiveTriggerTokens();
        int beforeMessages = messages.size();
        long beforeTokens = estimatedContextTokens > 0
                ? estimatedContextTokens : estimatePlanContextTokens(messages, tracker);
        List<LlmClient.Message> snapshot = List.copyOf(messages);
        try {
            AutoCompactionManager.Result result = autoCompactionManager.compactIfNeeded(
                    messages, trigger, (int) Math.min(Integer.MAX_VALUE, beforeTokens), usageRecorder);
            CompactionReport report = result.report();
            boolean changed = result.clearedToolResults() > 0 || result.compacted();
            if (!changed) {
                if (report != null && report.failureReason() != null) {
                    LangfuseTelemetry.recordCompaction(CompactionReason.THRESHOLD,
                            report.strategy() == null ? "none" : report.strategy(),
                            beforeTokens, estimatePlanContextTokens(messages, tracker), false,
                            report.durationMs(), false);
                }
                return;
            }
            tracker.invalidate();
            long afterTokens = estimatePlanContextTokens(messages, tracker);
            if (result.clearedToolResults() > 0) {
                Map<String, Object> metadata = CompactionRecords.metadata(CompactionReason.THRESHOLD,
                        null, report, "tool_result_clearing", beforeTokens, afterTokens, 0,
                        beforeMessages, messages.size());
                metadata.put("clearedToolResults", result.clearedToolResults());
                conversationLedger.appendEventStrict("compaction", "plan", actor, "automatic", metadata);
                LangfuseTelemetry.recordCompaction(CompactionReason.THRESHOLD, "tool_result_clearing",
                        beforeTokens, afterTokens, false, 0L, true);
            }
            if (result.compacted()) {
                String strategyName = report == null || report.strategy() == null
                        ? result.strategy().name().toLowerCase() : report.strategy();
                Map<String, Object> metadata = CompactionRecords.metadata(CompactionReason.THRESHOLD,
                        null, report, strategyName, beforeTokens, afterTokens, 0,
                        beforeMessages, messages.size());
                conversationLedger.appendEventStrict("compaction", "plan", actor, "automatic", metadata);
                LangfuseTelemetry.recordCompaction(CompactionReason.THRESHOLD, strategyName,
                        beforeTokens, afterTokens, report != null && report.splitTurn(),
                        report == null ? 0L : report.durationMs(), true);
                if (out != null) {
                    out.println("📦 上下文接近窗口上限，已把早期对话压缩为摘要后继续。");
                }
            }
        } catch (IOException persistenceFailure) {
            messages.clear();
            messages.addAll(snapshot);
            tracker.invalidate();
            log.warn("plan compaction persistence failed; restored original messages", persistenceFailure);
        } catch (Exception e) {
            messages.clear();
            messages.addAll(snapshot);
            tracker.invalidate();
            log.warn("conversationHistory compaction failed", e);
        }
    }

    private void commitRecoveryPlan(List<LlmClient.Message> messages, String actor,
                                    CompactionReport report, CompactionReason reason, String trigger,
                                    int contextTokensBefore, int contextTokensAfter,
                                    int attempts, int beforeMessages) throws IOException {
        String strategy = report == null || report.strategy() == null ? "none" : report.strategy();
        Map<String, Object> metadata = CompactionRecords.metadata(reason, trigger, report, strategy,
                contextTokensBefore, contextTokensAfter, attempts, beforeMessages, messages.size());
        conversationLedger.appendEventStrict("compaction", "plan", actor, "overflow_recovery", metadata);
    }

    private String buildSkillIndex() {
        if (skillRegistry == null) return "";
        try {
            return SkillIndexFormatter.format(skillRegistry.enabledSkills());
        } catch (Exception e) {
            log.warn("Failed to build skill index", e);
            return "";
        }
    }

    /**
     * 运行任务（自动判断是否需要规划）
     */
    public String run(String userInput) {
        return run(userInput, userInput);
    }

    /** Use submittedUserInput for policy decisions and userInput for expanded task context. */
    public String run(String userInput, String submittedUserInput) {
        return runWithOutcome(userInput, submittedUserInput).displayContent();
    }

    public ExecutionOutcome runWithOutcome(String userInput) { return runWithOutcome(userInput, userInput); }

    public ExecutionOutcome runWithOutcome(String userInput, String submittedUserInput) {
        return runWithOutcome(userInput, TaskContract.understand(submittedUserInput));
    }

    public ExecutionOutcome runWithOutcome(String userInput, TaskContract contract) {
        return runInternal(userInput, contract.goal(), false, contract);
    }

    /**
     * Runs an input that a trusted caller has already classified as an explicit task envelope.
     * URL provenance and no-web rules still come from {@code submittedUserInput}; only the
     * bare-title actionability heuristic is bypassed.
     */
    public String runExplicitTask(String userInput, String submittedUserInput) {
        return runExplicitTaskWithOutcome(userInput, submittedUserInput).displayContent();
    }

    public ExecutionOutcome runExplicitTaskWithOutcome(String userInput, String submittedUserInput) {
        return runInternal(userInput, submittedUserInput, true, TaskContract.understand(submittedUserInput));
    }

    private ExecutionOutcome runInternal(String userInput,
                               String submittedUserInput,
                               boolean explicitTaskEnvelope) {
        return runInternal(userInput, submittedUserInput, explicitTaskEnvelope,
                TaskContract.understand(submittedUserInput));
    }

    private ExecutionOutcome runInternal(String userInput,
                               String submittedUserInput,
                               boolean explicitTaskEnvelope, TaskContract contract) {
        ExecutionOutcome outcome = LangfuseTelemetry.observeTurn("plan",
                conversationLedger.isEnabled() ? conversationLedger.sessionId() : null,
                () -> runTraced(userInput, submittedUserInput, explicitTaskEnvelope, contract));
        return outcome.acceptance() == null ? new ExecutionOutcome(outcome.reason(), outcome.content(),
                outcome.displayContent(), TaskAcceptance.notEvaluated()) : outcome;
    }

    private ExecutionOutcome runTraced(String userInput,
                             String submittedUserInput,
                             boolean explicitTaskEnvelope, TaskContract contract) {
        TaskAcceptance acceptance = TaskAcceptance.fromContract(contract, toolRegistry.getProjectPath());
        log.info("Plan run started: inputLength={}", userInput == null ? 0 : userInput.length());
        submittedPolicyInput = submittedUserInput == null ? "" : submittedUserInput;
        turnToolPolicy = policyFor(submittedUserInput, explicitTaskEnvelope);
        conversationLedger.appendMessage(
                "plan", "plan-agent", "user_input", LlmClient.Message.user(userInput));
        StreamState streamState = new StreamState();
        try {
            if (CancellationContext.isCancelled()) {
                conversationLedger.appendEvent(
                        "run_cancelled", "plan", "plan-agent", "before_planning", Map.of());
                return new ExecutionOutcome(ExecutionOutcome.Reason.CANCELLED, CANCELLED_PLAN_MESSAGE);
            }
            PlanRunOutcome outcome = runWithPlan(userInput, streamState, explicitTaskEnvelope, acceptance);
            if (outcome.persistAssistantMessage() && outcome.result() != null && !outcome.result().isBlank()) {
                conversationLedger.appendMessage(
                        "plan",
                        "plan-agent",
                        "run_result",
                        LlmClient.Message.assistant(outcome.result()));
            }
            if (outcome.autoExtractEligible() && !CancellationContext.isCancelled()) {
                int saved = memoryManager.extractFactsFromUserTurn(submittedUserInput).size();
                if (saved > 0) {
                    out.println("💾 自动提取并保存 " + saved
                            + " 条项目事实（待核实；可用 /memory list 查看和删除）。");
                }
            }
            ExecutionOutcome root = outcome.outcome();
            String display = streamState.hasStreamedOutput() && (outcome.result() == null || outcome.result().isBlank())
                    ? "" : root.displayContent();
            return new ExecutionOutcome(root.reason(), root.content(), display,
                    root.completed() ? acceptance.verify() : TaskAcceptance.notEvaluated());
        } catch (Exception e) {
            if (CancellationContext.isCancelled()) {
                conversationLedger.appendEvent("run_cancelled", "plan", "plan-agent", "model_request", Map.of());
                return new ExecutionOutcome(ExecutionOutcome.Reason.CANCELLED, CANCELLED_PLAN_MESSAGE);
            }
            log.error("Plan run failed", e);
            String errorMessage = "❌ 执行失败: " + e.getMessage();
            conversationLedger.appendMessage(
                    "plan",
                    "plan-agent",
                    "run_error",
                    LlmClient.Message.assistant(errorMessage));
            return new ExecutionOutcome(e instanceof IOException ? ExecutionOutcome.Reason.MODEL_ERROR
                    : ExecutionOutcome.Reason.EXECUTION_ERROR, errorMessage);
        }
    }

/**
     * 使用Plan-and-Execute模式执行
     */
    private PlanRunOutcome runWithPlan(String goal,
                                       StreamState streamState,
                                       boolean explicitTaskEnvelope, TaskAcceptance acceptance) throws IOException {
        ExecutionPlan plan = planner.createPlan(goal);
        return reviewAndExecutePlan(plan, streamState, explicitTaskEnvelope, 0, acceptance);
    }

    private PlanRunOutcome reviewAndExecutePlan(ExecutionPlan plan,
                                                StreamState streamState,
                                                boolean explicitTaskEnvelope,
                                                int replansUsed, TaskAcceptance acceptance) throws IOException {
        while (true) {
            PlanReviewDecision decision = reviewHandler.review(plan.getGoal(), plan);
            if (decision == null || decision.action() == PlanReviewAction.EXECUTE) {
                return PlanRunOutcome.executed(executePlan(plan, streamState, explicitTaskEnvelope, replansUsed, acceptance));
            }

            if (decision.action() == PlanReviewAction.CANCEL) {
                return PlanRunOutcome.canceled("⏹️ 已取消本次计划执行。");
            }

            String feedback = decision.feedback() == null ? "" : decision.feedback().trim();
            if (feedback.isEmpty()) {
                return PlanRunOutcome.executed(executePlan(plan, streamState, explicitTaskEnvelope, replansUsed, acceptance));
            }

            out.println("📝 已收到补充要求，正在修改计划...\n");
            submittedPolicyInput = submittedPolicyInput + "\n补充要求：" + feedback;
            turnToolPolicy = policyFor(submittedPolicyInput, explicitTaskEnvelope);
            plan = planner.revisePlan(plan, feedback);
        }
    }

    private TurnToolPolicy policyFor(String submittedUserInput, boolean explicitTaskEnvelope) {
        return explicitTaskEnvelope
                ? TurnToolPolicy.forExplicitTask(
                        submittedUserInput,
                        toolRegistry.isSharedBrowserSession(),
                        toolRegistry.hasAgentOwnedCurrentBrowserPage())
                : TurnToolPolicy.fromUserInput(
                        submittedUserInput,
                        toolRegistry.isSharedBrowserSession(),
                        toolRegistry.hasAgentOwnedCurrentBrowserPage());
    }

    private ExecutionOutcome executePlan(ExecutionPlan plan,
                               StreamState streamState,
                               boolean explicitTaskEnvelope,
                               int replansUsed, TaskAcceptance acceptance) throws IOException {
        log.info("Executing plan: goal='{}', taskCount={}", plan.getGoal(), plan.getAllTasks().size());
        out.println("🚀 开始执行计划...\n");

        plan.markStarted();
        PlanObservation observation = new PlanObservation(executionObserver, acceptance);
        long planStart = observation.now();
        observation.emit(() -> new PlanExecutionObserver.PlanStarted(
                observation.executionId, planStart, plan.getId(),
                PlanExecutionObserver.TextFingerprint.of(plan.getGoal()),
                plan.getAllTasks().stream().map(task -> new PlanExecutionObserver.TaskNode(
                        task.getId(), task.getType(),
                        PlanExecutionObserver.TextFingerprint.of(task.getDescription()),
                        task.getDependencies())).toList(), plan.getExecutionOrder()));
        List<String> failureLines = new ArrayList<>();
        List<ExecutionOutcome.Reason> reasons = new ArrayList<>();
        Map<String, Boolean> streamedTaskOutputs = new HashMap<>();
        Map<String, TurnToolPolicy.TrustedUrlContext> taskTrustedUrls = new HashMap<>();
        boolean stopAfterBatch = false;

        while (!stopAfterBatch) {
            if (CancellationContext.isCancelled()) {
                return cancelPlan(plan, streamedTaskOutputs);
            }
            List<Task> executableTasks = getExecutableTasksInOrder(plan);
            if (executableTasks.isEmpty()) {
                break;
            }

            List<TaskExecutionResult> batchResults = executeTaskBatch(
                    plan, executableTasks, streamState, taskTrustedUrls, observation);
            for (TaskExecutionResult result : batchResults) {
                // Cancellation notices are not work output; the task already retains actual tools/stream fragments.
                if (result.result() != null && result.outcome().reason() != ExecutionOutcome.Reason.CANCELLED)
                    result.task().rememberPartialResult(result.result());
                reasons.add(result.outcome().reason());
            }
            // 取消会打断本轮正在执行的任务，这些中断不是任务本身失败，不能再触发重新规划
            if (CancellationContext.isCancelled()) {
                return cancelPlan(plan, streamedTaskOutputs);
            }
            for (TaskExecutionResult batchResult : batchResults) {
                Task task = batchResult.task();

                if (!batchResult.failed() && !batchResult.outcome().completed()) {
                    if (batchResult.outcome().reason() == ExecutionOutcome.Reason.CANCELLED) {
                        return cancelPlan(plan, streamedTaskOutputs);
                    }
                    // Budget termination is not task success and must not trigger exception-driven replanning.
                    task.markIncomplete(batchResult.result(), batchResult.outcome().reason().name());
                    failureLines.add("任务 " + task.getId() + " 部分完成: " + batchResult.outcome().reason());
                    if (!batchResult.streamedOutput() && batchResult.result() != null) {
                        failureLines.add(batchResult.result());
                    }
                    out.println("⚠️ 部分完成 [" + task.getId() + "]\n");
                    for (Task skipped : plan.skipDependentsOf(task.getId())) {
                        failureLines.add("任务 " + skipped.getId() + " 已跳过: 依赖的任务 " + task.getId() + " 未完成");
                    }
                    continue;
                }

                if (!batchResult.failed()) {
                    task.markCompleted(batchResult.result());
                    taskTrustedUrls.put(task.getId(), batchResult.trustedUrls());
                    streamedTaskOutputs.put(task.getId(), batchResult.streamedOutput());
                    log.info("Task completed: {} status={} resultChars={}",
                            task.getId(), task.getStatus(), batchResult.result() == null ? 0 : batchResult.result().length());
                    if (batchResult.streamedOutput() || batchResult.result() == null || batchResult.result().isBlank()) {
                        out.println("✅ 完成 [" + task.getId() + "]\n");
                    } else {
                        out.println("✅ 完成 [" + task.getId() + "]: "
                                + batchResult.result().substring(0, Math.min(100, batchResult.result().length())) + "\n");
                    }
                    continue;
                }

                String errorMessage = failureMessage(batchResult.error());
                task.markFailed(errorMessage);
                log.warn("Task failed: {} error={}", task.getId(), errorMessage);
                out.println("❌ 失败 [" + task.getId() + "]: " + errorMessage + "\n");

                failureLines.add("任务 " + task.getId() + " 失败: " + errorMessage);
                if (task.hasAttemptedToolExecution() && task.getResult() != null && !task.getResult().isBlank()) {
                    failureLines.add("失败任务保留的部分输出（不代表任务完成）:\n[" + task.getId() + "] " + task.getResult());
                }

                if (!stopAfterBatch && plan.getProgress() < 0.5) {
                    int maxReplans = maxReplans();
                    FailureRecoveryPolicy.Decision recovery = FailureRecoveryPolicy.decide(
                            batchResult.outcome(), batchResult.error(), llmClient.managesRequestRetries(),
                            plan.getAllTasks().stream().noneMatch(Task::hasAttemptedToolExecution),
                            task.isRecoveryBudgetAvailable(replansUsed), replansUsed, maxReplans);
                    if (recovery == FailureRecoveryPolicy.Decision.CANCELLED) {
                        return cancelPlan(plan, streamedTaskOutputs);
                    }
                    if (recovery == FailureRecoveryPolicy.Decision.REPLAN) {
                        out.println("🔄 尝试重新规划（第 " + (replansUsed + 1) + "/" + maxReplans + " 次）...\n");
                        ExecutionPlan replanned;
                        try { replanned = planner.replan(plan, errorMessage); }
                        catch (IOException failure) {
                            if (CancellationContext.isCancelled()) return cancelPlan(plan, streamedTaskOutputs);
                            throw failure;
                        }
                        return reviewAndExecutePlan(replanned, streamState, explicitTaskEnvelope, replansUsed + 1, acceptance)
                                .outcome();
                    }
                    if (recovery != FailureRecoveryPolicy.Decision.REPLAN_LIMIT) {
                        failureLines.add("任务 " + task.getId() + " 不自动重新规划: " + recovery);
                        for (Task skipped : plan.skipDependentsOf(task.getId())) {
                            failureLines.add("任务 " + skipped.getId() + " 已跳过: 依赖的任务 " + task.getId() + " 失败");
                        }
                        continue;
                    }
                    // 与重规划触发点保持一致：不再启动任何新任务，只收完本批已返回的结果
                    String stopNotice = "已达到重新规划上限（" + maxReplans + " 次），停止执行剩余任务";
                    out.println("🛑 " + stopNotice + "。\n");
                    failureLines.add(stopNotice);
                    stopAfterBatch = true;
                    continue;
                }

                for (Task skipped : plan.skipDependentsOf(task.getId())) {
                    failureLines.add("任务 " + skipped.getId() + " 已跳过: 依赖的任务 " + task.getId() + " 失败");
                }
            }
        }

        if (stopAfterBatch) {
            for (Task skipped : plan.skipAllPending()) {
                failureLines.add("任务 " + skipped.getId() + " 已跳过: 已达到重新规划上限");
            }
        }

        if (!plan.isAllCompleted() && !plan.hasFailed()) {
            plan.markFailed();
            return new ExecutionOutcome(ExecutionOutcome.Reason.EXECUTION_ERROR,
                    "⚠️ 计划未能继续推进，存在未满足依赖的任务。");
        }

        if (plan.hasFailed()) {
            plan.markFailed();
            ExecutionOutcome.Reason reason = ExecutionOutcome.aggregateReason(reasons);
            if (reason == ExecutionOutcome.Reason.COMPLETED) reason = ExecutionOutcome.Reason.EXECUTION_ERROR;
            String display = "⚠️ 计划部分完成，有任务失败。\n" + buildPartialResult(plan, streamedTaskOutputs, failureLines);
            String full = "⚠️ 计划部分完成，有任务失败。\n" + buildPartialResult(plan, Map.of(), failureLines);
            for (Task task : plan.getAllTasks()) {
                if (task.getStatus() != Task.TaskStatus.COMPLETED && task.getResult() != null
                        && !task.getResult().isBlank() && !full.contains(task.getResult()))
                    full += "\n[" + task.getId() + "] " + task.getResult();
            }
            return new ExecutionOutcome(reason, full, display);
        }

        String planSummary = buildFinalResult(plan, streamedTaskOutputs);

        plan.markCompleted();
        String fullSummary = buildFinalResult(plan, Map.of());
        return new ExecutionOutcome(ExecutionOutcome.Reason.COMPLETED,
                "✅ 计划执行完成！" + (fullSummary.isBlank() ? "" : "\n" + fullSummary),
                "✅ 计划执行完成！" + (planSummary.isBlank() ? "" : "\n" + planSummary));
    }

    private ExecutionOutcome cancelPlan(ExecutionPlan plan, Map<String, Boolean> streamedTaskOutputs) {
        plan.markCancelled();
        for (Task task : plan.getAllTasks()) {
            if (task.getStatus() == Task.TaskStatus.RUNNING) {
                task.markIncomplete(task.getResult(), ExecutionOutcome.Reason.CANCELLED.name());
            }
        }
        plan.skipAllPending();
        List<String> retained = plan.getExecutionOrder().stream().map(plan::getTask)
                .filter(task -> task.getResult() != null && !task.getResult().isBlank())
                .filter(task -> !Boolean.TRUE.equals(streamedTaskOutputs.get(task.getId())))
                .map(task -> "[" + task.getId() + "] " + task.getResult()).toList();
        String display = retained.isEmpty() ? CANCELLED_PLAN_MESSAGE
                : CANCELLED_PLAN_MESSAGE + "\n已保留的部分结果（不代表整个计划完成）:\n" + String.join("\n", retained);
        String full = plan.getExecutionOrder().stream().map(plan::getTask)
                .filter(task -> task.getResult() != null && !task.getResult().isBlank())
                .map(task -> "[" + task.getId() + "] " + task.getResult()).collect(Collectors.joining("\n"));
        return new ExecutionOutcome(ExecutionOutcome.Reason.CANCELLED,
                full.isBlank() ? CANCELLED_PLAN_MESSAGE : CANCELLED_PLAN_MESSAGE + "\n已保留的部分结果（不代表整个计划完成）:\n" + full,
                display);
    }

    private List<Task> getExecutableTasksInOrder(ExecutionPlan plan) {
        Set<String> executableIds = plan.getExecutableTasks().stream()
                .map(Task::getId)
                .collect(Collectors.toCollection(LinkedHashSet::new));

        return plan.getExecutionOrder().stream()
                .filter(executableIds::contains)
                .map(plan::getTask)
                .toList();
    }

    private List<TaskExecutionResult> executeTaskBatch(ExecutionPlan plan, List<Task> executableTasks,
                                                       StreamState streamState,
                                                       Map<String, TurnToolPolicy.TrustedUrlContext> taskTrustedUrls,
                                                       PlanObservation observation) {
        if (executableTasks.size() == 1) {
            Task task = executableTasks.get(0);
            log.info("Executing single task: {} type={}", task.getId(), task.getType());
            out.println("▶️ 执行任务 [" + task.getId() + "]: " + task.getDescription());
            task.markStarted();

            try {
                return List.of(TaskExecutionResult.returned(task, executeTask(
                        plan.getGoal(), plan, task, streamState, out, taskTrustedUrls, observation)));
            } catch (Exception e) {
                return List.of(TaskExecutionResult.failure(task, e));
            }
        }

        String parallelTaskIds = executableTasks.stream()
                .map(Task::getId)
                .collect(Collectors.joining(", "));
        log.info("Executing parallel batch: {}", parallelTaskIds);
        out.println("⚡ 本轮并行执行 " + executableTasks.size() + " 个任务: " + parallelTaskIds);

        ExecutorService executor = Executors.newFixedThreadPool(Math.min(executableTasks.size(), 4), r -> {
            Thread t = new Thread(r, "simplecli-plan-executor");
            t.setDaemon(true);
            return t;
        });
        try {
            Map<String, ByteArrayOutputStream> buffers = new LinkedHashMap<>();
            List<Future<TaskExecutionResult>> futures = new ArrayList<>();
            for (Task task : executableTasks) {
                out.println("▶️ 并行任务 [" + task.getId() + "]: " + task.getDescription());
                task.markStarted();
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                buffers.put(task.getId(), baos);
                PrintStream taskOut = new PrintStream(baos, true, StandardCharsets.UTF_8);
                futures.add(executor.submit(LangfuseTelemetry.wrap(() -> {
                    try {
                        return TaskExecutionResult.returned(task, executeTask(
                                plan.getGoal(), plan, task, streamState, taskOut, taskTrustedUrls, observation));
                    } catch (Exception e) {
                        return TaskExecutionResult.failure(task, e);
                    }
                })));
            }

            List<TaskExecutionResult> results = new ArrayList<>();
            for (Future<TaskExecutionResult> future : futures) {
                try {
                    results.add(future.get());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    results.add(TaskExecutionResult.failure(executableTasks.get(results.size()), e));
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause();
                    Exception error = cause instanceof Exception exception
                            ? exception
                            : new RuntimeException(cause);
                    results.add(TaskExecutionResult.failure(executableTasks.get(results.size()), error));
                }
            }

            // 按任务顺序 flush 各缓冲区到 stdout，避免并行输出交错
            for (Task task : executableTasks) {
                ByteArrayOutputStream buf = buffers.get(task.getId());
                if (buf != null && buf.size() > 0) {
                    out.print(buf.toString(StandardCharsets.UTF_8));
                    out.flush();
                }
            }

            return results;
        } finally {
            executor.shutdownNow();
        }
    }

    /**
     * 执行单个任务（支持多轮工具调用）
     */
    private TaskRunResult executeTask(String goal, ExecutionPlan plan, Task task,
                                      StreamState streamState, PrintStream out,
                                      Map<String, TurnToolPolicy.TrustedUrlContext> taskTrustedUrls,
                                      PlanObservation observation) throws IOException {
        long entered = observation.now();
        observation.emit(() -> new PlanExecutionObserver.TaskEntered(
                observation.executionId, entered, task.getId(), Thread.currentThread().getId()));
        try {
            TaskRunResult result = executeObservedTask(
                    goal, plan, task, streamState, out, taskTrustedUrls, observation);
            long exited = observation.now();
            observation.emit(() -> new PlanExecutionObserver.TaskExited(
                    observation.executionId, exited, task.getId(), PlanExecutionObserver.ExitKind.RETURNED,
                    PlanExecutionObserver.TextFingerprint.of(result.result()), null));
            return result;
        } catch (IOException | RuntimeException | Error e) {
            long exited = observation.now();
            observation.emit(() -> new PlanExecutionObserver.TaskExited(
                    observation.executionId, exited, task.getId(), PlanExecutionObserver.ExitKind.THREW,
                    PlanExecutionObserver.TextFingerprint.of(null), e.getClass().getName()));
            throw e;
        }
    }

    private TaskRunResult executeObservedTask(String goal, ExecutionPlan plan, Task task,
                                              StreamState streamState, PrintStream out,
                                              Map<String, TurnToolPolicy.TrustedUrlContext> taskTrustedUrls,
                                              PlanObservation observation) throws IOException {
        List<TurnToolPolicy.TrustedUrlContext> dependencyUrls = task.getDependencies().stream()
                .map(taskTrustedUrls::get)
                .filter(Objects::nonNull)
                .toList();
        TurnToolPolicy taskToolPolicy = turnToolPolicy.forkWithTrustedUrls(dependencyUrls);
        try {
            return executeTaskWithPolicy(
                    goal, plan, task, streamState, out, dependencyUrls, taskToolPolicy, observation);
        } finally {
            taskToolPolicy.releaseBrowserLease();
        }
    }

    private TaskRunResult executeTaskWithPolicy(
            String goal, ExecutionPlan plan, Task task, StreamState streamState, PrintStream out,
            List<TurnToolPolicy.TrustedUrlContext> dependencyUrls,
            TurnToolPolicy taskToolPolicy, PlanObservation observation) throws IOException {
        String prompt = promptAssembler.assemble(PromptMode.PLAN, PromptContext.builder()
                .projectMemoryContext(buildProjectMemoryContext())
                .variable("taskType", task.getType())
                .variable("taskDescription", task.getDescription())
                .externalContext(buildExternalContext())
                .skillIndex(buildSkillIndex())
                .toolsEnabled(llmClient == null || llmClient.supportsTools())
                .build());

        // 注入长期记忆上下文
        String memoryContext = memoryManager.buildContextForQuery(
                task.getDescription(),
                memoryManager.getContextProfile().memoryContextTokens());
        String taskInput = buildTaskContext(goal, plan, task, dependencyUrls);
        if (!memoryContext.isEmpty()) {
            taskInput = taskInput + "\n\n" + memoryContext;
        }

        String actor = "task:" + task.getId();
        List<LlmClient.Message> messages = new ArrayList<>();
        appendTaskMessage(messages, actor, "system_prompt", LlmClient.Message.system(prompt));
        LlmClient.Message inputMessage = ImageReferenceParser.userMessage(
                taskInput, Path.of(toolRegistry.getProjectPath()));
        appendTaskMessage(
                messages,
                actor,
                "task_input",
                inputMessage);
        long inputPrepared = observation.now();
        observation.emit(() -> new PlanExecutionObserver.TaskInputPrepared(
                observation.executionId, inputPrepared, task.getId(),
                PlanExecutionObserver.TextFingerprint.of(inputMessage.content()), inputMessage.imagePartCount(),
                task.getDependencies().stream().map(plan::getTask).filter(Objects::nonNull)
                        .map(dep -> new PlanExecutionObserver.DependencyInput(dep.getId(), dep.getStatus(),
                                PlanExecutionObserver.TextFingerprint.of(dep.getResult()))).toList()));

        // 每个任务一个循环体，独占预算、任务流式渲染和结果累积；各阶段动作由内核按
        // 共享次序调用。IO 失败按 Plan 自己的策略原样抛给上层（恢复策略按 IOException
        // 分类），只先记部分结果再收尾。
        PlanTaskLoopBody loop = new PlanTaskLoopBody(task, taskToolPolicy, observation, actor,
                messages, streamState, out);
        try {
            return AgentExecutionKernel.runLoop(llmClient, messages, loop.streamRenderer, loop.budget,
                    log, "plan-task task=" + task.getId(), loop);
        } catch (IOException failure) {
            String partial = (loop.allResults.toString() + loop.streamRenderer.currentContent).trim();
            if (!partial.isBlank()) task.rememberPartialResult(partial);
            loop.streamRenderer.finish();
            throw failure;
        }
    }

    /**
     * Plan 单任务在共享循环里的各阶段动作（次序由 {@link AgentExecutionKernel#runLoop} 负责）。
     * 实例是一个任务独占的：预算、任务流式渲染、结果累积都不跨任务复用。
     */
    private final class PlanTaskLoopBody implements AgentExecutionKernel.LoopBody<TaskRunResult> {
        final AgentBudget budget = AgentBudget.fromSystemProperties();
        final TaskStreamRenderer streamRenderer;
        final StringBuilder allResults = new StringBuilder();
        private final Task task;
        private final TurnToolPolicy taskToolPolicy;
        private final PlanObservation observation;
        private final String actor;
        private final List<LlmClient.Message> messages;
        private final PrintStream out;
        private final RunawayGuard runawayGuard = new RunawayGuard();
        private final ContextUsageTracker usageTracker = new ContextUsageTracker();
        private final ContextRecoveryController recoveryController = new ContextRecoveryController();
        private final ContextRecoveryController.RecoveryHost recoveryHost =
                new ContextRecoveryController.RecoveryHost() {
                    @Override
                    public List<LlmClient.Message> history() {
                        return messages;
                    }

                    @Override
                    public CompactionSettings settings() {
                        return autoCompactionManager.settings();
                    }

                    @Override
                    public String modelKey() {
                        return PlanExecuteAgent.this.modelKey();
                    }

                    @Override
                    public int estimateContextTokens() {
                        return (int) Math.min(Integer.MAX_VALUE,
                                estimatePlanContextTokens(messages, usageTracker));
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
                        commitRecoveryPlan(messages, actor, report, reason, trigger,
                                contextTokensBefore, contextTokensAfter, attempts, beforeMessages);
                    }

                    @Override
                    public void prepareRetry() {
                        streamRenderer.resetBetweenIterations();
                    }
                };
        private TurnToolPolicy.ToolExposure exposure;

        PlanTaskLoopBody(Task task, TurnToolPolicy taskToolPolicy, PlanObservation observation,
                         String actor, List<LlmClient.Message> messages, StreamState streamState,
                         PrintStream out) {
            this.task = task;
            this.taskToolPolicy = taskToolPolicy;
            this.observation = observation;
            this.actor = actor;
            this.messages = messages;
            this.out = out;
            this.streamRenderer = new TaskStreamRenderer(task.getId(), streamState, out);
            this.recoveryController.onNewTask(PlanExecuteAgent.this.modelKey());
        }

        @Override
        public AgentExecutionKernel.IterationPreparation prepareIteration(int iteration) {
            // 调 LLM 前评估 messages 是否接近 window 上限；超阈值压缩早期消息为摘要。
            injectPendingLspDiagnostics(messages, out, actor);
            long estimatedContext = estimatePlanContextTokens(messages, usageTracker);
            maybeCompactHistory(messages, out, actor, usageTracker, estimatedContext, budget::recordTokens);

            List<LlmClient.Tool> toolDefinitions = llmClient.supportsTools()
                    ? toolRegistry.getToolDefinitions()
                    : null;
            exposure = taskToolPolicy.expose(toolDefinitions);
            // A failed admitted turn has still consumed its iteration. Replanning must not reset that limit.
            task.setRecoveryIterationAllowance(budget.check() == AgentBudget.ExitReason.WITHIN_BUDGET
                    ? budget.hardMaxIterations() - budget.iteration() : 0);
            return new AgentExecutionKernel.IterationPreparation(
                    exposure.definitions(),
                    invocations -> taskToolPolicy.execute(toolRegistry, invocations, exposure));
        }

        @Override
        public TaskRunResult budgetExhausted(AgentBudget.ExitReason exitReason) {
            return finalizePartialTask(task, messages, actor, exitReason, budget, allResults,
                    streamRenderer, taskToolPolicy, out);
        }

        @Override
        public TaskRunResult cancelledBeforeIteration() {
            streamRenderer.finish();
            return TaskRunResult.of(new ExecutionOutcome(ExecutionOutcome.Reason.CANCELLED,
                            "⏹️ 已取消任务 [" + task.getId() + "]。"),
                    streamRenderer.hasStreamedOutput(), taskToolPolicy);
        }

        @Override
        public TaskRunResult cancelledDuringModelTurn() {
            String partial = (allResults.toString() + streamRenderer.currentContent).trim();
            if (!partial.isBlank()) task.rememberPartialResult(partial);
            streamRenderer.finish();
            return TaskRunResult.of(new ExecutionOutcome(ExecutionOutcome.Reason.CANCELLED,
                            "⏹️ 已取消任务 [" + task.getId() + "]。"),
                    streamRenderer.hasStreamedOutput(), taskToolPolicy);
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
        public TaskRunResult finalResponse(int iteration, LlmClient.ChatResponse response) {
            log.info("Task {} iteration {} response: toolCalls={}, reasoningChars={}, contentChars={}",
                    task.getId(),
                    iteration,
                    response.toolCalls() == null ? 0 : response.toolCalls().size(),
                    response.reasoningContent() == null ? 0 : response.reasoningContent().length(),
                    response.content() == null ? 0 : response.content().length());
            conversationLedger.appendMessage(
                    "plan",
                    actor,
                    "llm_response",
                    LlmClient.Message.assistant(response.reasoningContent(), response.content()));
            memoryManager.recordTokenUsage(
                    budget.totalInputTokens(),
                    budget.totalOutputTokens(),
                    budget.totalCachedInputTokens());
            if (!allResults.isEmpty() && (response.content() == null || response.content().isBlank())) {
                String toolOnlyResult = allResults.toString().trim();
                streamRenderer.finish();
                return TaskRunResult.of(toolOnlyResult, streamRenderer.hasStreamedOutput(), taskToolPolicy);
            }
            streamRenderer.finish();
            if (llmClient.looksLikeUnexecutedToolCall(response.content())) {
                out.println(AnsiStyle.subtle(Agent.UNEXECUTED_TOOL_CALL_NOTICE));
            }
            return TaskRunResult.of(response.content(), streamRenderer.hasStreamedOutput(), taskToolPolicy);
        }

        @Override
        public void beforeToolExecution(int iteration, LlmClient.ChatResponse response) {
            log.info("Task {} iteration {} response: toolCalls={}, reasoningChars={}, contentChars={}",
                    task.getId(),
                    iteration,
                    response.toolCalls() == null ? 0 : response.toolCalls().size(),
                    response.reasoningContent() == null ? 0 : response.reasoningContent().length(),
                    response.content() == null ? 0 : response.content().length());
            // 有工具调用：执行工具并将结果回灌到消息历史
            printToolCalls(out, taskToolPolicy.visibleToolCalls(response.toolCalls(), exposure));
            appendTaskMessage(messages, actor, "llm_response", LlmClient.Message.assistant(
                    response.reasoningContent(),
                    response.content(),
                    response.toolCalls()
            ));
            usageTracker.record(messages, response, PlanExecuteAgent.this.modelKey());

            // 在工具执行前 flush 并重置流式渲染器：避免 Markdown renderer pending 文本
            // 被 HITL 提示"跨过"导致 🧠 / 🤖 标题与内容错位
            streamRenderer.resetBetweenIterations();

            // No idempotency contract exists for arbitrary tools, including MCP tools. Fail closed on replay.
            task.markToolExecutionAttempted();
            for (LlmClient.ToolCall toolCall : response.toolCalls()) {
                String toolName = toolCall.function().name();
                log.info("Task {} scheduling tool {}", task.getId(), toolName);
                log.debug("Task {} tool args [{}]: {}", task.getId(), toolName, toolCall.function().arguments());
            }
            if (response.toolCalls().size() > 1) {
                log.info("Task {} executing {} tool calls in parallel", task.getId(), response.toolCalls().size());
            }
        }

        @Override
        public void afterToolExecution(int iteration, List<ToolExecutionResult> toolResults) {
            observation.acceptance.observe(toolResults);
            long returned = observation.now();
            observation.emit(() -> {
                List<PlanExecutionObserver.ToolResult> snapshots = new ArrayList<>();
                for (int i = 0; i < toolResults.size(); i++) {
                    ToolExecutionResult result = toolResults.get(i);
                    snapshots.add(new PlanExecutionObserver.ToolResult(i, result.id(), result.name(),
                            PlanExecutionObserver.TextFingerprint.of(result.argumentsJson()),
                            PlanExecutionObserver.TextFingerprint.of(result.result()), result.successful(),
                            result.timedOut(), result.imageParts().size()));
                }
                return new PlanExecutionObserver.ToolBatchReturned(
                        observation.executionId, returned, task.getId(), iteration, snapshots);
            });
            for (ToolExecutionResult result : toolResults) {
                log.debug("Task {} tool result preview [{}]: {}", task.getId(), result.name(), preview(result.result(), 300));
            }
            LoadedSkillMessages.Injection skills = LoadedSkillMessages.prepare(
                    toolResults,
                    toolRegistry.getSkillRegistry(),
                    messages);
            List<ToolExecutionResult> executedResults = skills.results();
            for (ToolExecutionResult toolResult : executedResults) {
                allResults.append(toolResult.result()).append("\n");
                appendTaskMessage(
                        messages,
                        actor,
                        "tool_execution",
                        ToolResultMessages.toolText(toolResult));
            }
            task.rememberPartialResult(allResults.toString().trim());
            for (LlmClient.Message image : ToolResultMessages.imageMessages(executedResults)) {
                appendTaskMessage(messages, actor, "image_tool_result", image);
            }
            appendLoadedSkillMessage(messages, skills.message(), actor);
            runawayGuard.observe(executedResults).ifPresent(reminder -> {
                appendTaskMessage(messages, actor, "runaway_reminder", LlmClient.Message.user(reminder));
                out.println(AnsiStyle.subtle("  ↻ [" + task.getId() + "] 检测到重复的工具调用，已提醒模型换个思路"));
            });
        }
    }

    /** load_skill 成功后，本任务的下一次 LLM 请求前就把 Skill 正文追加进任务消息。 */
    private void appendLoadedSkillMessage(List<LlmClient.Message> messages, String skills, String actor) {
        if (!skills.isEmpty()) {
            appendTaskMessage(messages, actor, "skill_injection", LlmClient.Message.user(skills));
        }
    }

    /** 命中显式预算后，以一次无工具调用整理计划任务的部分成果。 */
    private TaskRunResult finalizePartialTask(
            Task task,
            List<LlmClient.Message> messages,
            String actor,
            AgentBudget.ExitReason exitReason,
            AgentBudget budget,
            StringBuilder allResults,
            TaskStreamRenderer streamRenderer,
            TurnToolPolicy taskToolPolicy,
            PrintStream out) {
        String description = budget.describeExit(exitReason);
        log.warn("Plan task {} exhausted budget: reason={}, iteration={}, tokens={}/{}",
                task.getId(), exitReason, budget.iteration(),
                budget.totalInputTokens() + budget.totalOutputTokens(), budget.tokenBudget());
        appendTaskMessage(
                messages,
                actor,
                "budget_finalization",
                LlmClient.Message.user(budget.finalizationInstruction(exitReason)));
        out.println(AnsiStyle.section("⚠️ 任务 [" + task.getId() + "] 执行预算已触发，正在整理部分结果"));

        String content;
        try {
            LlmClient.ChatResponse response = AgentExecutionKernel.requestFinalizationTurn(
                    llmClient, messages, streamRenderer, budget, log,
                    "Plan task " + task.getId() + " budget finalization");
            content = response.content() == null ? "" : response.content().trim();
            appendTaskMessage(
                    messages,
                    actor,
                    "budget_finalization_response",
                    LlmClient.Message.assistant(response.reasoningContent(), response.content()));
        } catch (IOException e) {
            log.error("Plan task {} finalization call failed after budget exhaustion", task.getId(), e);
            content = "收尾调用失败：" + e.getMessage();
        }

        if (content.isBlank()) {
            content = allResults.toString().trim();
        }
        String partialResult = formatPartialResult(description, content);
        memoryManager.recordTokenUsage(
                budget.totalInputTokens(),
                budget.totalOutputTokens(),
                budget.totalCachedInputTokens());
        streamRenderer.finish();
        return TaskRunResult.of(ExecutionOutcome.budgetExhausted(exitReason, partialResult),
                streamRenderer.hasStreamedOutput(), taskToolPolicy);
    }

    private String formatPartialResult(String description, String content) {
        String heading = "⚠️ 部分完成（" + description + "）";
        return content == null || content.isBlank() ? heading : heading + "\n\n" + content;
    }

    private String buildExternalContext() {
        if (!memoryManager.getContextProfile().mcpResourceIndexEnabled()) {
            return "";
        }
        try {
            String context = externalContextSupplier.get();
            return context == null ? "" : context.trim();
        } catch (Exception e) {
            log.warn("Failed to build external context for plan task", e);
            return "";
        }
    }

    private String buildProjectMemoryContext() {
        try {
            return ProjectMemoryLoader.createDefault(Path.of(toolRegistry.getProjectPath())).loadForPrompt();
        } catch (Exception e) {
            log.warn("Failed to load SIMPLECLI.md project memory", e);
            return "";
        }
    }

    private void injectPendingLspDiagnostics(List<LlmClient.Message> messages, PrintStream out,
                                             String actor) {
        LspDiagnosticReport report = toolRegistry.flushPendingLspDiagnostics();
        if (report == null || report.isEmpty()) {
            return;
        }
        appendTaskMessage(
                messages,
                actor,
                "lsp_diagnostics",
                LlmClient.Message.user(report.promptText()));
        out.println(report.displayText());
        log.info("Injected LSP diagnostics into plan task conversation");
    }

    private String preview(String content, int maxLength) {
        if (content == null) {
            return "";
        }
        String normalized = content.replace("\r\n", "\n").replace('\r', '\n');
        if (normalized.length() <= maxLength) {
            return normalized;
        }
        return normalized.substring(0, maxLength) + "...";
    }

    private void appendTaskMessage(List<LlmClient.Message> messages, String actor,
                                   String source, LlmClient.Message message) {
        messages.add(message);
        conversationLedger.appendMessage("plan", actor, source, message);
    }

    private static void printToolCalls(PrintStream out, List<LlmClient.ToolCall> toolCalls) {
        for (String line : ToolCallLabels.groupedDetailLines(ToolCallLabels.groupByName(toolCalls))) {
            out.println(line);
        }
    }

    private static final class StreamState {
        private volatile boolean streamedOutput;

        private void markStreamed() {
            this.streamedOutput = true;
        }

        private boolean hasStreamedOutput() {
            return streamedOutput;
        }
    }

    private static final class TaskStreamRenderer implements LlmClient.StreamListener {
        private final String taskId;
        private final StreamState streamState;
        private final PrintStream out;
        private final StringBuilder pendingReasoning = new StringBuilder();
        private final StringBuilder lateReasoning = new StringBuilder();
        private final StringBuilder currentContent = new StringBuilder();
        private TerminalMarkdownRenderer reasoningRenderer;
        private TerminalMarkdownRenderer contentRenderer;
        private boolean reasoningStarted;
        private boolean contentStarted;
        private boolean streamedOutput;

        private TaskStreamRenderer(String taskId, StreamState streamState, PrintStream out) {
            this.taskId = taskId;
            this.streamState = streamState;
            this.out = out;
        }

        @Override
        public synchronized void onReasoningDelta(String delta) {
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
                out.println(AnsiStyle.heading("🧠 任务思考 [" + taskId + "]"));
                reasoningRenderer = new TerminalMarkdownRenderer(out);
                reasoningRenderer.append(pendingReasoning.toString());
                pendingReasoning.setLength(0);
                reasoningStarted = true;
                streamedOutput = true;
                streamState.markStreamed();
            } else {
                reasoningRenderer.append(delta);
            }
            out.flush();
        }

        @Override
        public synchronized void onContentDelta(String delta) {
            if (delta == null || delta.isEmpty()) {
                return;
            }
            currentContent.append(delta);
            if (!contentStarted) {
                if (reasoningStarted && reasoningRenderer != null) {
                    reasoningRenderer.finish();
                    out.println();
                } else if (pendingReasoning.length() > 0 && !pendingReasoning.toString().isBlank()) {
                    out.println(AnsiStyle.heading("🧠 任务思考 [" + taskId + "]"));
                    TerminalMarkdownRenderer r = new TerminalMarkdownRenderer(out);
                    r.append(pendingReasoning.toString());
                    r.finish();
                    out.println();
                    pendingReasoning.setLength(0);
                    reasoningStarted = true;
                }
                // content 可能只是 tool-call 前的叙述，也可能是最终回答，用"输出"避免误导。
                out.println(AnsiStyle.section("🤖 任务输出 [" + taskId + "]"));
                contentRenderer = new TerminalMarkdownRenderer(out);
                contentStarted = true;
                streamedOutput = true;
                streamState.markStreamed();
            }
            contentRenderer.append(delta);
            out.flush();
        }

        private synchronized void finish() {
            if (streamedOutput) {
                if (reasoningRenderer != null) {
                    reasoningRenderer.finish();
                }
                if (contentRenderer != null) {
                    contentRenderer.finish();
                }
                flushLateReasoning();
                out.println("\n");
            }
        }

        /**
         * 两次 iteration 之间（通常是一次 tool-call 分支完成后）调用：收尾当前渲染器并重置状态，
         * 让下一轮迭代能重新打印 🧠 / 🤖 标题，避免标题和内容被 HITL / 工具执行中断而错位。
         */
        private synchronized void resetBetweenIterations() {
            currentContent.setLength(0);
            if (reasoningRenderer != null) {
                reasoningRenderer.finish();
                reasoningRenderer = null;
            }
            if (contentRenderer != null) {
                contentRenderer.finish();
                contentRenderer = null;
            }
            flushLateReasoning();
            pendingReasoning.setLength(0);
            reasoningStarted = false;
            contentStarted = false;
            if (streamedOutput) {
                out.println();
            }
        }

        private synchronized boolean hasStreamedOutput() {
            return streamedOutput;
        }

        private void flushLateReasoning() {
            String late = lateReasoning.toString().trim();
            if (late.isEmpty()) {
                lateReasoning.setLength(0);
                return;
            }
            out.println();
            out.println(AnsiStyle.heading("🧠 补充思考 [" + taskId + "]"));
            TerminalMarkdownRenderer renderer = new TerminalMarkdownRenderer(out);
            renderer.append(late);
            renderer.finish();
            lateReasoning.setLength(0);
        }
    }

    private String buildTaskContext(String goal, ExecutionPlan plan, Task task,
                                    List<TurnToolPolicy.TrustedUrlContext> dependencyUrls) {
        StringBuilder context = new StringBuilder();
        context.append("总目标：").append(goal).append("\n");
        context.append("当前任务：").append(task.getDescription()).append("\n");

        if (task.getDependencies().isEmpty()) {
            context.append("依赖任务：无\n");
        } else {
            context.append("依赖任务结果：\n");
            for (String depId : task.getDependencies()) {
                Task dep = plan.getTask(depId);
                if (dep == null) {
                    continue;
                }
                context.append("- ").append(dep.getId())
                        .append(" / ").append(dep.getDescription())
                        .append(" / 状态=").append(dep.getStatus())
                        .append("\n");
                if (dep.getResult() != null && !dep.getResult().isBlank()) {
                    context.append(dep.getResult()).append("\n");
                }
            }
        }

        Set<String> trustedDependencyUrls = dependencyUrls.stream()
                .flatMap(contextItem -> contextItem.urls().stream())
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (!trustedDependencyUrls.isEmpty()) {
            context.append("依赖分支经 web_search 验证的 URL（可供当前任务抓取/导航）：\n");
            trustedDependencyUrls.forEach(url -> context.append("- ").append(url).append("\n"));
        }

        context.append("请执行此任务。如果是ANALYSIS或VERIFICATION类型，请基于以上上下文直接给出结果。");
        return context.toString();
    }

    /**
     * 有任务失败时的汇总：先列出已完成任务的结果（已流式展示过的不重复），
     * 再列失败和被跳过的任务，避免用户只看到失败信息而丢掉已经完成的工作。
     */
    private String buildPartialResult(ExecutionPlan plan, Map<String, Boolean> streamedTaskOutputs,
                                      List<String> failureLines) {
        List<String> completed = plan.getExecutionOrder().stream()
                .map(plan::getTask)
                .filter(task -> task != null && task.getStatus() == Task.TaskStatus.COMPLETED)
                .filter(task -> !Boolean.TRUE.equals(streamedTaskOutputs.get(task.getId())))
                .filter(task -> task.getResult() != null && !task.getResult().isBlank())
                .map(task -> "[" + task.getId() + "] " + task.getResult())
                .toList();
        StringBuilder summary = new StringBuilder();
        if (!completed.isEmpty()) {
            summary.append("已完成的任务结果:\n").append(String.join("\n", completed)).append("\n");
        }
        summary.append(String.join("\n", failureLines));
        return summary.toString();
    }

    /** 异常消息可能为空（比如线程中断），失败原因至少要写出异常类型。 */
    static String failureMessage(Exception error) {
        if (error == null) {
            return "未知错误";
        }
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }

    static int maxReplans() {
        String configured = System.getProperty(MAX_REPLANS_PROPERTY);
        if (configured == null || configured.isBlank()) {
            configured = System.getenv(MAX_REPLANS_ENV);
        }
        if (configured == null || configured.isBlank()) {
            return DEFAULT_MAX_REPLANS;
        }
        try {
            return Math.max(0, Integer.parseInt(configured.trim()));
        } catch (NumberFormatException e) {
            log.warn("忽略无效的 {}={}，使用默认值 {}", MAX_REPLANS_PROPERTY, configured, DEFAULT_MAX_REPLANS);
            return DEFAULT_MAX_REPLANS;
        }
    }

    private String buildFinalResult(ExecutionPlan plan, Map<String, Boolean> streamedTaskOutputs) {
        StringBuilder result = new StringBuilder();
        List<Task> leafTasks = plan.getAllTasks().stream()
                .filter(task -> task.getDependents().isEmpty())
                .toList();

        for (Task task : leafTasks) {
            if (Boolean.TRUE.equals(streamedTaskOutputs.get(task.getId()))) {
                continue;
            }
            if (task.getResult() == null || task.getResult().isBlank()) {
                continue;
            }
            if (!result.isEmpty()) {
                result.append("\n");
            }
            result.append("[").append(task.getId()).append("] ").append(task.getResult());
        }

        if (!result.isEmpty()) {
            return result.toString();
        }

        return plan.getAllTasks().stream()
                .filter(task -> !Boolean.TRUE.equals(streamedTaskOutputs.get(task.getId())))
                .filter(task -> task.getResult() != null && !task.getResult().isBlank())
                .reduce((first, second) -> second)
                .map(Task::getResult)
                .orElse("");
    }

}
