package com.simplecli.agent;
import com.simplecli.core.AgentBudget;
import com.simplecli.core.AgentExecutionKernel;
import com.simplecli.core.ContextRecoveryDecision;
import com.simplecli.core.ContextRecoveryTrigger;
import com.simplecli.core.ToolExecutionResult;
import com.simplecli.observability.LangfuseTelemetry;

import com.simplecli.llm.LlmClient;
import com.simplecli.context.CompactionReason;
import com.simplecli.context.CompactionSettings;
import com.simplecli.context.ContextProfile;
import com.simplecli.context.ContextUsageTracker;
import com.simplecli.context.TokenUsageFormatter;
import com.simplecli.history.BranchSummaries;
import com.simplecli.history.ConversationLedger;
import com.simplecli.history.SessionProjection;
import com.simplecli.history.SessionTreeIndex;
import com.simplecli.history.TreeSession;
import com.simplecli.lsp.LspDiagnosticReport;
import com.simplecli.memory.AutoCompactionManager;
import com.simplecli.memory.TokenUsageRecorder;
import com.simplecli.memory.CompactionReport;
import com.simplecli.memory.ExplicitMemoryHints;
import com.simplecli.memory.MemoryManager;
import com.simplecli.prompt.PromptAssembler;
import com.simplecli.prompt.PromptContext;
import com.simplecli.prompt.PromptMode;
import com.simplecli.prompt.ProjectMemoryLoader;
import com.simplecli.render.PlainRenderer;
import com.simplecli.render.Renderer;
import com.simplecli.tui.StatusInfo;
import com.simplecli.ai.runtime.CancellationContext;
import com.simplecli.runtime.RootTaskScope;
import com.simplecli.skill.SkillIndexFormatter;
import com.simplecli.skill.SkillRegistry;
import com.simplecli.snapshot.SnapshotService;
import com.simplecli.tui.AnsiStyle;
import com.simplecli.tool.LoadedSkillMessages;
import com.simplecli.tool.ToolRegistry;
import com.simplecli.tool.TurnToolPolicy;
import com.simplecli.tui.TerminalMarkdownRenderer;
import com.simplecli.image.ImageReferenceParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Agent 核心类 - 实现 ReAct 循环
 */
public class Agent {
    private static final Logger log = LoggerFactory.getLogger(Agent.class);
    /** 正文里残留了没被执行的工具调用文本时给用户的提示，三条执行路径共用。 */
    static final String UNEXECUTED_TOOL_CALL_NOTICE =
            "  ⚠ 上面有一段工具调用格式的文本没有被执行（本轮没有开放对应工具，或格式无法解析）；"
                    + "如果它是你要求展示的示例，可以忽略这条提示";
    private static final java.util.regex.Pattern RESTORED_WEB_COMMAND = java.util.regex.Pattern.compile(
            "(?i)(?:^|[;&|\\s\"])(?:curl|wget|httpie|lynx)(?:$|[\\s\"])");
    private LlmClient llmClient;
    private final ToolRegistry toolRegistry;
    private final List<LlmClient.Message> conversationHistory;
    private final MemoryManager memoryManager;
    private final AutoCompactionManager autoCompactionManager;
    private final ContextUsageTracker usageTracker = new ContextUsageTracker();
    private ConversationLedger conversationLedger = ConversationLedger.disabled();
    private TreeSession treeSession = new TreeSession(ConversationLedger.disabled(), null);
    private String treeSessionProject = "";
    private TreeSession.TurnStart activeTreeTurn;
    private boolean treeTurnMayHaveWrittenFiles;
    private boolean legacyRestoreDuringTurn;
    private final java.util.Map<String, TreeSession.ToolWrite> treeTurnToolWrites =
            new java.util.LinkedHashMap<>();
    private Supplier<String> externalContextSupplier = () -> "";
    private SkillRegistry skillRegistry;
    private Renderer renderer;
    private Supplier<Boolean> hitlEnabledSupplier = () -> false;
    private Supplier<String> sessionModeSupplier = () -> null;
    private boolean returnFinalResponseWhenStreamed;
    private final PromptAssembler promptAssembler = PromptAssembler.createDefault();
    private SnapshotService attachedSnapshotListener;

    public Agent(LlmClient llmClient) {
        this(llmClient, new ToolRegistry());
    }

    public Agent(LlmClient llmClient, ToolRegistry toolRegistry) {
        this.llmClient = llmClient;
        this.toolRegistry = toolRegistry;
        this.conversationHistory = new ArrayList<>();
        this.memoryManager = new MemoryManager(llmClient);
        this.autoCompactionManager = new AutoCompactionManager(llmClient);
        this.toolRegistry.setContextProfile(memoryManager.getContextProfile());
        this.toolRegistry.setCurrentModel(llmClient.getProviderName(), llmClient.getModelName());
        this.memoryManager.setProjectPath(this.toolRegistry.getProjectPath());
        this.memoryManager.setExternalContextTracker(this.toolRegistry.getExternalContextTracker());
        this.toolRegistry.setMemoryWriter((fact, scope, replaceId, keepBoth) ->
                memoryManager.storeFact(fact, scope, replaceId, keepBoth).describe());
        conversationHistory.add(LlmClient.Message.system(buildSystemPrompt("")));
        attachSnapshotListener();
    }

    private void attachSnapshotListener() {
        SnapshotService service = toolRegistry.getSnapshotService();
        if (service != null && service != attachedSnapshotListener) {
            service.setBaselineInvalidator(reason -> invalidateTreeBaseline(reason));
            attachedSnapshotListener = service;
        }
    }

    /**
     * Attaches the append-only session ledger used by the CLI entry point. Existing
     * in-memory history is not replayed except for the current system prompt, because
     * callers attach the ledger immediately after constructing the Agent.
     */
    public void setConversationLedger(ConversationLedger conversationLedger) {
        ConversationLedger next = conversationLedger == null
                ? ConversationLedger.disabled()
                : conversationLedger;
        if (this.conversationLedger == next) {
            return;
        }
        this.conversationLedger = next;
        this.treeSession = new TreeSession(next, Path.of(toolRegistry.getProjectPath()));
        this.treeSessionProject = toolRegistry.getProjectPath();
        if (!conversationHistory.isEmpty()) {
            this.conversationLedger.appendMessage(
                    "react", "agent", "session_attach", conversationHistory.get(0));
        }
    }

    /** 当前项目的树形会话入口；项目路径变化时重建轻量包装，不保留第二份历史。 */
    public TreeSession getTreeSession() {
        attachSnapshotListener();
        String project = toolRegistry.getProjectPath();
        if (treeSession == null || treeSession.ledger() != conversationLedger
                || !java.util.Objects.equals(treeSessionProject, project)) {
            treeSession = new TreeSession(conversationLedger, Path.of(project));
            treeSessionProject = project;
        }
        return treeSession;
    }

    public void setLlmClient(LlmClient llmClient) {
        this.llmClient = llmClient;
        this.memoryManager.setLlmClient(llmClient);
        this.autoCompactionManager.setLlmClient(llmClient);
        // 模型切换后旧的供应商用量和旧的上下文窗口假设都不再可靠。
        this.usageTracker.invalidate();
        this.toolRegistry.setContextProfile(memoryManager.getContextProfile());
        this.toolRegistry.setCurrentModel(llmClient.getProviderName(), llmClient.getModelName());
    }

    /** 测试/评测可注入压缩配置；默认从系统属性/环境变量读取。 */
    public void setCompactionSettings(CompactionSettings settings) {
        this.autoCompactionManager.setSettings(settings);
    }

    public CompactionSettings compactionSettings() {
        return autoCompactionManager.settings();
    }

    private String modelKey() {
        return llmClient == null ? "" : llmClient.getProviderName() + "/" + llmClient.getModelName();
    }

    /** 当前窗口下的主动压缩阈值（在旧公式基础上允许配置更大的预留把阈值提前）。 */
    private int effectiveTriggerTokens() {
        ContextProfile profile = memoryManager.getContextProfile();
        return autoCompactionManager.settings().triggerTokens(
                profile.maxContextWindow(), profile.compressionTriggerTokens());
    }

    public void setExternalContextSupplier(Supplier<String> externalContextSupplier) {
        this.externalContextSupplier = externalContextSupplier == null ? () -> "" : externalContextSupplier;
    }

    public void setSkillRegistry(SkillRegistry skillRegistry) {
        this.skillRegistry = skillRegistry;
    }

    public void setRenderer(Renderer renderer) {
        this.renderer = renderer;
    }

    public void setReturnFinalResponseWhenStreamed(boolean returnFinalResponseWhenStreamed) {
        this.returnFinalResponseWhenStreamed = returnFinalResponseWhenStreamed;
    }

    /**
     * 注入 HITL 启用状态的快照源，用于状态栏 / StatusInfo 显示。
     * Main 启动后用 {@code reactAgent.setHitlEnabledSupplier(hitlHandler::isEnabled)} 接进来。
     */
    public void setHitlEnabledSupplier(Supplier<Boolean> supplier) {
        this.hitlEnabledSupplier = supplier == null ? () -> false : supplier;
    }

    /** 状态栏左侧的会话模式文案（auto / plan / yolo / ask），由 CLI 的模式切换提供。 */
    public void setSessionModeSupplier(Supplier<String> supplier) {
        this.sessionModeSupplier = supplier == null ? () -> null : supplier;
    }

    /**
     * 获取渲染器；首次调用时如果未设置，懒加载一个 {@link PlainRenderer} 兜底，
     * 保证旧调用方（构造 Agent 后没有 setRenderer 的代码、单测等）行为不变。
     */
    private Renderer renderer() {
        if (renderer == null) {
            renderer = new PlainRenderer();
        }
        return renderer;
    }

    /**
     * 运行 Agent 循环
     */
    public String run(String userInput) {
        return run(userInput, userInput);
    }

    /**
     * Runs with expanded delivery content while deriving tool authority only from
     * the text the user actually submitted.
     */
    public String run(String userInput, String submittedUserInput) {
        return runInternal(userInput, submittedUserInput, false, false).displayContent();
    }

    /** Machine-readable termination with full output even when the UI already streamed it. */
    public ExecutionOutcome runWithOutcome(String userInput) {
        return runWithOutcome(userInput, userInput);
    }

    public ExecutionOutcome runWithOutcome(String userInput, String submittedUserInput) {
        return runWithOutcome(userInput, TaskContract.understand(submittedUserInput));
    }

    public ExecutionOutcome runWithOutcome(String userInput, TaskContract contract) {
        return runMachine(userInput, contract, false);
    }

    public ExecutionOutcome runExplicitTaskWithOutcome(String userInput, String submittedUserInput) {
        return runMachine(userInput, TaskContract.understand(submittedUserInput), true);
    }

    private ExecutionOutcome runMachine(String userInput, TaskContract contract, boolean explicitTaskEnvelope) {
        try {
            ExecutionOutcome outcome = runInternal(userInput, contract.goal(), explicitTaskEnvelope, true, contract);
            return outcome.acceptance() == null
                    ? new ExecutionOutcome(outcome.reason(), outcome.content(), outcome.displayContent(),
                            TaskAcceptance.notEvaluated()) : outcome;
        } catch (RootTaskScope.RootRequestBudgetExceededException budgetStop) {
            // 预算异常先转成明确终止原因，禁止被下面的通用异常处理覆盖成执行错误
            return new ExecutionOutcome(ExecutionOutcome.Reason.MODEL_REQUEST_BUDGET_EXCEEDED,
                    "⚠️ 根任务模型请求预算已耗尽。", "⚠️ 根任务模型请求预算已耗尽。",
                    TaskAcceptance.notEvaluated());
        } catch (RuntimeException failure) {
            return new ExecutionOutcome(isRunCancelled() ? ExecutionOutcome.Reason.CANCELLED
                    : ExecutionOutcome.Reason.EXECUTION_ERROR, "❌ 执行失败: " + failure.getMessage(),
                    "❌ 执行失败: " + failure.getMessage(), TaskAcceptance.notEvaluated());
        }
    }

    /**
     * Runs an input that a trusted caller has already classified as an explicit task envelope.
     * URL provenance and no-web rules still come from {@code submittedUserInput}; only the
     * bare-title actionability heuristic is bypassed.
     */
    public String runExplicitTask(String userInput, String submittedUserInput) {
        return runInternal(userInput, submittedUserInput, true, false).displayContent();
    }

    private ExecutionOutcome runInternal(String userInput, String submittedUserInput,
                                         boolean explicitTaskEnvelope, boolean retainStreamedContent) {
        return runInternal(userInput, submittedUserInput, explicitTaskEnvelope, retainStreamedContent,
                TaskContract.understand(submittedUserInput));
    }

    private ExecutionOutcome runInternal(String userInput, String submittedUserInput,
                                         boolean explicitTaskEnvelope, boolean retainStreamedContent,
                                         TaskContract contract) {
        return LangfuseTelemetry.observeTurn("react",
                conversationLedger.isEnabled() ? conversationLedger.sessionId() : null,
                () -> runTraced(userInput, submittedUserInput, explicitTaskEnvelope, retainStreamedContent, contract));
    }

    private ExecutionOutcome runTraced(String userInput, String submittedUserInput,
                                       boolean explicitTaskEnvelope, boolean retainStreamedContent,
                                       TaskContract contract) {
        log.info("ReAct run started: inputLength={}", userInput == null ? 0 : userInput.length());
        TurnToolPolicy turnToolPolicy = explicitTaskEnvelope
                ? TurnToolPolicy.forExplicitTask(
                        submittedUserInput,
                        toolRegistry.isSharedBrowserSession(),
                        toolRegistry.hasAgentOwnedCurrentBrowserPage())
                : TurnToolPolicy.fromUserInput(
                        submittedUserInput,
                        toolRegistry.isSharedBrowserSession(),
                        toolRegistry.hasAgentOwnedCurrentBrowserPage());
        if (turnToolPolicy.headlineOnly()) {
            renderer().stream().println(AnsiStyle.subtle(
                    "  ℹ 这句输入看起来是标题或摘录，本轮未开放联网工具；需要搜索或抓取时请说明要做什么"));
        }
        //处理进入本轮之前的附加消息
        pruneHistoricalImagePayloads(); //清理历史消息的图片
        recordExpandedMcpResources(userInput, submittedUserInput);//记录输入中已展开的 MCP 资源相关信息
        storeExplicitBrowserMemoryHint(userInput);//处理用户明确表达的浏览器记忆提示

        // 检索相关长期记忆，注入到 system prompt
        ContextProfile contextProfile = memoryManager.getContextProfile();
        String memoryContext = LangfuseTelemetry.observeStage(
                "memory retrieval",
                () -> memoryManager.buildContextForQuery(
                        userInput, contextProfile.memoryContextTokens()
                ));
        String taskContext = contract.executionView(userInput);
        if (TestReviewPrompt.appliesTo(submittedUserInput)) {
            taskContext = TestReviewPrompt.appendTo(taskContext);
            log.info("Test review guidance enabled for this ReAct turn");
        }
        updateSystemPromptWithMemory(memoryContext, taskContext);
        String turnSystemPrompt = conversationHistory.get(0).content();//保存第一条sys
        //把Q加入对话中
        appendConversationMessage(ImageReferenceParser.userMessage(
                userInput,
                Path.of(toolRegistry.getProjectPath())), "user_input");
        // 每次运行构造一个循环体，独占本轮的预算、流式渲染器、推理文本和部分结果累积；
        // 各阶段动作由内核按共享次序调用。主退出条件 = LLM 自己决定（不再调用工具就返回），
        // budget 仅在显式 token / 硬轮数预算命中或检测到死循环时兜底；默认不限制轮数。
        // 失败转结果是 ReAct 自己的策略，所以 IOException / RuntimeException 在这里分派。
        ReactLoopBody loop = new ReactLoopBody(turnToolPolicy, turnSystemPrompt, contract,
                submittedUserInput, retainStreamedContent);
        try {
            return AgentExecutionKernel.runLoop(llmClient, conversationHistory, loop.streamRenderer,
                    loop.budget, log, "react", loop);
        } catch (IOException failure) {
            return loop.modelIoFailure(failure);
        } catch (RootTaskScope.RootRequestBudgetExceededException budgetStop) {
            if (!retainStreamedContent) throw budgetStop; // 旧字符串接口仍按原约定抛出。
            return loop.rootBudgetExhausted();
        } catch (RuntimeException failure) {
            return loop.executionError(failure);
        }
    }

    /**
     * ReAct 在共享循环里的各阶段动作（次序由 {@link AgentExecutionKernel#runLoop} 负责）。
     * 实例是一次运行独占的：预算、流式渲染、推理文本、部分结果都不跨运行复用。
     */
    private final class ReactLoopBody implements AgentExecutionKernel.LoopBody<ExecutionOutcome> {
        final AgentBudget budget = AgentBudget.fromSystemProperties();
        final StreamRenderer streamRenderer = new StreamRenderer(renderer());
        private final TaskAcceptance acceptance;
        private final RunawayGuard runawayGuard = new RunawayGuard();
        private final StringBuilder reasoningTranscript = new StringBuilder();
        private final StringBuilder partialToolResults = new StringBuilder();
        private final long startNanos = System.nanoTime();
        private final TurnToolPolicy turnToolPolicy;
        private final String turnSystemPrompt;
        private final String submittedUserInput;
        private final boolean retainStreamedContent;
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
                        return Agent.this.modelKey();
                    }

                    @Override
                    public int estimateContextTokens() {
                        return (int) Math.min(Integer.MAX_VALUE, estimateCurrentContextTokens());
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
                        // 摘要请求也消耗当前任务的预算；按响应使用量回调，每条摘要只记一次。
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
                        commitRecoveryReact(report, reason, trigger, contextTokensBefore,
                                contextTokensAfter, attempts, beforeMessages);
                    }

                    @Override
                    public void prepareRetry() {
                        streamRenderer.resetBetweenIterations();
                    }
                };
        private TurnToolPolicy.ToolExposure exposure;

        ReactLoopBody(TurnToolPolicy turnToolPolicy, String turnSystemPrompt, TaskContract contract,
                      String submittedUserInput, boolean retainStreamedContent) {
            this.turnToolPolicy = turnToolPolicy;
            this.turnSystemPrompt = turnSystemPrompt;
            this.submittedUserInput = submittedUserInput;
            this.retainStreamedContent = retainStreamedContent;
            this.acceptance = TaskAcceptance.fromContract(contract, toolRegistry.getProjectPath());
            this.recoveryController.onNewTask(modelKey());
            pushStatus(budget, startNanos, "running");
        }

        @Override
        public AgentExecutionKernel.IterationPreparation prepareIteration(int iteration) {
            // 调 LLM 前只评估真正发送的 conversationHistory。会话记忆快速路径和完整摘要
            // 回退路径都由同一个协调器管理，不再复制一份影子短期记忆。
            RootTaskScope root = RootTaskScope.current();
            if (root != null) {
                for (String supplement : root.drainSteering()) {
                    appendConversationMessage(LlmClient.Message.user(supplement), "user_steering");
                }
            }
            injectPendingLspDiagnostics();
            LangfuseTelemetry.observeStage("context maintenance", () -> {
                maybeCompactHistory(budget::recordTokens);//检查上下文压缩
                return null;
            });
            List<LlmClient.Tool> toolDefinitions = llmClient.supportsTools()
                    ? toolRegistry.getToolDefinitions()
                    : null;
            exposure = turnToolPolicy.expose(toolDefinitions);
            updateSystemPromptForTools(turnSystemPrompt, exposure.definitions());
            logRequestContext("react iteration=" + iteration, exposure.definitions());
            streamRenderer.beginThinking();
            return new AgentExecutionKernel.IterationPreparation(
                    exposure.definitions(),
                    invocations -> {
                        RootTaskScope active = RootTaskScope.current();
                        if (active != null && active.hasSteering()) {
                            return invocations.stream().map(call -> new ToolExecutionResult(
                                    call.id(), call.name(), call.argumentsJson(),
                                    "用户补充了要求，此批工具尚未执行，请根据新要求重新决定。",
                                    0, false, List.of(), false, List.of())).toList();
                        }
                        return turnToolPolicy.execute(toolRegistry, invocations, exposure);
                    });
        }

        @Override
        public ExecutionOutcome budgetExhausted(AgentBudget.ExitReason exitReason) {
            return finalizePartialResult(exitReason, budget, startNanos, reasoningTranscript, streamRenderer,
                    turnSystemPrompt, retainStreamedContent, partialToolResults);
        }

        @Override
        public ExecutionOutcome cancelledBeforeIteration() {
            log.info("ReAct run cancelled before iteration");
            LangfuseTelemetry.recordFailure("CANCELLED");
            pushStatus(budget, startNanos, "idle");
            return incompleteOutcome(ExecutionOutcome.Reason.CANCELLED, "⏹️ 已取消当前任务。",
                    partialToolResults, streamRenderer);
        }

        @Override
        public ExecutionOutcome cancelledDuringModelTurn() {
            log.info("ReAct run cancelled during model turn");
            LangfuseTelemetry.recordFailure("CANCELLED");
            streamRenderer.finish();
            pushStatus(budget, startNanos, "idle");
            return incompleteOutcome(ExecutionOutcome.Reason.CANCELLED, "⏹️ 已取消当前任务。",
                    partialToolResults, streamRenderer);
        }

        @Override
        public boolean continueAfterResponse(int iteration, LlmClient.ChatResponse response) {
            RootTaskScope root = RootTaskScope.current();
            if (root == null || !root.hasSteering() || root.exhausted()
                    || budget.check() != AgentBudget.ExitReason.WITHIN_BUDGET) return false;
            appendReasoning(reasoningTranscript, response.reasoningContent());
            conversationHistory.add(LlmClient.Message.assistant(response.content()));
            usageTracker.record(conversationHistory, response, modelKey());
            conversationLedger.appendMessage("react", "agent", "llm_response",
                    LlmClient.Message.assistant(response.reasoningContent(), response.content()));
            streamRenderer.resetBetweenIterations();
            return true;
        }

        @Override
        public ExecutionOutcome finalResponse(int iteration, LlmClient.ChatResponse response) {
            appendReasoning(reasoningTranscript, response.reasoningContent());
            // Keep the delivery view compatible with providers that do not require
            // final-turn reasoning replay, while the raw ledger preserves the complete response.
            conversationHistory.add(LlmClient.Message.assistant(response.content()));
            usageTracker.record(conversationHistory, response, modelKey());
            conversationLedger.appendMessage(
                    "react",
                    "agent",
                    "llm_response",
                    LlmClient.Message.assistant(
                            response.reasoningContent(),
                            response.content()));

            // 记录 token 使用
            memoryManager.recordTokenUsage(budget.totalInputTokens(), budget.totalOutputTokens(), budget.totalCachedInputTokens());
            reportAutomaticallySavedFacts(submittedUserInput);
            pushStatus(budget, startNanos, "idle");
            log.info("ReAct run finished: inputTokens={}, outputTokens={}, reasoningChars={}, answerChars={}",
                    budget.totalInputTokens(),
                    budget.totalOutputTokens(),
                    response.reasoningContent() == null ? 0 : response.reasoningContent().length(),
                    response.content() == null ? 0 : response.content().length());
            if (log.isDebugEnabled()) {
                log.debug("Assistant answer preview: {}", preview(response.content(), 500));
            }

            boolean unexecutedToolCall = llmClient.looksLikeUnexecutedToolCall(response.content());
            if (streamRenderer.hasStreamedOutput()) {
                streamRenderer.finish();
                if (unexecutedToolCall) {
                    renderer().stream().println(AnsiStyle.subtle(UNEXECUTED_TOOL_CALL_NOTICE));
                }
                String full = response.content() == null ? "" : response.content().trim();
                return new ExecutionOutcome(ExecutionOutcome.Reason.COMPLETED, full,
                        returnFinalResponseWhenStreamed ? full : "", acceptance.verify());
            }
            streamRenderer.clearThinkingPanel();
            String answer = formatUserFacingResponse(reasoningTranscript.toString(), response.content());
            String finalAnswer = unexecutedToolCall ? answer + "\n\n" + UNEXECUTED_TOOL_CALL_NOTICE : answer;
            return new ExecutionOutcome(ExecutionOutcome.Reason.COMPLETED,
                    finalAnswer, finalAnswer, acceptance.verify());
        }

        /** ReAct 自己的失败策略：模型请求 IO 失败转成不完整结果（再判一次取消态决定文案）。 */
        private ExecutionOutcome modelIoFailure(IOException failure) {
            log.error("LLM call failed in ReAct loop", failure);
            LangfuseTelemetry.recordFailure("LLM_IO_ERROR");
            streamRenderer.finish();
            pushStatus(budget, startNanos, "idle");
            return incompleteOutcome(isRunCancelled() ? ExecutionOutcome.Reason.CANCELLED
                            : ExecutionOutcome.Reason.MODEL_ERROR,
                    isRunCancelled() ? "⏹️ 已取消当前任务。" : "❌ 调用 LLM 失败: " + failure.getMessage(),
                    partialToolResults, streamRenderer);
        }

        private ExecutionOutcome rootBudgetExhausted() {
            if (isRunCancelled()) {
                return cancelledDuringModelTurn();
            }
            RootTaskScope root = RootTaskScope.current();
            boolean tokenBudget = root != null && root.admissionBlocked() && !root.requestLimitReached();
            streamRenderer.finish();
            pushStatus(budget, startNanos, "idle");
            return incompleteOutcome(tokenBudget ? ExecutionOutcome.Reason.TOKEN_BUDGET_EXCEEDED
                            : ExecutionOutcome.Reason.MODEL_REQUEST_BUDGET_EXCEEDED,
                    tokenBudget ? "⚠️ 根任务 Token 预算已耗尽。" : "⚠️ 根任务模型请求预算已耗尽。",
                    partialToolResults, streamRenderer);
        }

        /** ReAct 自己的失败策略：循环内的运行时异常按旧入口语义分派。 */
        private ExecutionOutcome executionError(RuntimeException failure) {
            if (!retainStreamedContent) throw failure; // Preserve the legacy String API exception behavior.
            streamRenderer.finish();
            pushStatus(budget, startNanos, "idle");
            return incompleteOutcome(isRunCancelled() ? ExecutionOutcome.Reason.CANCELLED
                            : ExecutionOutcome.Reason.EXECUTION_ERROR,
                    "❌ 执行失败: " + failure.getMessage(), partialToolResults, streamRenderer);
        }

        @Override
        public void beforeToolExecution(int iteration, LlmClient.ChatResponse response) {
            appendReasoning(reasoningTranscript, response.reasoningContent());
            log.info("LLM requested {} tool call(s) in iteration {}", response.toolCalls().size(), iteration);
            // 添加助手消息（包含工具调用）
            appendConversationMessage(LlmClient.Message.assistant(
                    response.reasoningContent(),
                    response.content(),
                    response.toolCalls()
            ), "llm_response");
            usageTracker.record(conversationHistory, response, modelKey());

            // 在工具执行前就 flush 本轮流式渲染器，避免 TerminalMarkdownRenderer
            // 内部 pending 缓冲区（仅按换行 flush）里的文本被 HITL 提示"跨过"
            // 造成标题和内容错位。重置后下一轮迭代的 reasoning/content 会重新打印标题。
            streamRenderer.resetBetweenIterations();
            renderer().appendToolCalls(
                    turnToolPolicy.visibleToolCalls(response.toolCalls(), exposure));

            for (LlmClient.ToolCall toolCall : response.toolCalls()) {
                String toolName = toolCall.function().name();
                log.info("Scheduling tool: {} (iteration={})", toolName, iteration);
                log.debug("Tool args [{}]: {}", toolName, toolCall.function().arguments());
            }
            if (response.toolCalls().size() > 1) {
                log.info("Executing {} tool calls; read-only calls run in parallel (iteration={})",
                        response.toolCalls().size(), iteration);
            }
        }

        @Override
        public void afterToolExecution(int iteration, List<ToolExecutionResult> toolResults) {
            for (ToolExecutionResult result : toolResults) {
                log.debug("Tool result preview [{}]: {}", result.name(), preview(result.result(), 300));
                emitToolResultSummary(result);
            }
            LoadedSkillMessages.Injection skills = LoadedSkillMessages.prepare(
                    toolResults,
                    toolRegistry.getSkillRegistry(),
                    conversationHistory);
            List<ToolExecutionResult> executedResults = skills.results();
            acceptance.observe(executedResults);
            for (ToolExecutionResult toolResult : executedResults) {
                partialToolResults.append(toolResult.result()).append('\n');
                if (treeTurnMayHaveWrittenFilesFor(toolResult.name())) {
                    treeTurnMayHaveWrittenFiles = true;
                }
                if (activeTreeTurn != null && toolResult.successful()) {
                    if ("revert_turn".equals(toolResult.name())) {
                        legacyRestoreDuringTurn = true;
                    }
                    recordTreeToolWrite(toolResult);
                }
                appendConversationMessage(ToolResultMessages.toolText(toolResult), "tool_execution");
            }
            for (LlmClient.Message image : ToolResultMessages.imageMessages(executedResults)) {
                appendConversationMessage(image, "image_tool_result");
            }
            appendLoadedSkillMessage(skills.message());
            runawayGuard.observe(executedResults).ifPresent(Agent.this::appendRunawayReminder);//把本轮工具结果给检测器
            pushStatus(budget, startNanos, "running");
        }

        @Override
        public void modelTurnAccepted(int iteration, LlmClient.ChatResponse response) {
            // 拿到有效响应即视为有进展，重置溢出恢复尝试标记并上报恢复成功。
            recoveryController.onModelTurnAccepted();
        }

        @Override
        public ContextRecoveryDecision recoverFromModelFailure(
                int iteration, ContextRecoveryTrigger trigger, IOException failure) {
            return recoveryController.recover(trigger, failure, recoveryHost);
        }
    }

    private static boolean isRunCancelled() {
        return CancellationContext.isCancelled() || Thread.currentThread().isInterrupted();
    }

    private static ExecutionOutcome incompleteOutcome(ExecutionOutcome.Reason reason, String notice,
                                                       StringBuilder toolResults, StreamRenderer renderer) {
        String partial = (toolResults.toString() + renderer.currentContent).trim();
        return new ExecutionOutcome(reason, partial.isBlank() ? notice
                : notice + "\n\n已取得的部分结果（不代表任务完成）：\n" + partial);
    }

    /**
     * 预算安全阀命中后只允许一次无工具模型调用，把已完成工作整理成可交付的部分结果。
     * 这次调用不重新进入 ReAct 循环，也不暴露任何工具。
     */
    private ExecutionOutcome finalizePartialResult(
            AgentBudget.ExitReason exitReason,
            AgentBudget budget,
            long startNanos,
            StringBuilder reasoningTranscript,
            StreamRenderer streamRenderer,
            String baseSystemPrompt, boolean retainStreamedContent, StringBuilder partialToolResults) {
        String description = budget.describeExit(exitReason);
        log.warn("ReAct run exhausted budget: reason={}, iteration={}, tokens={}/{}",
                exitReason, budget.iteration(),
                (long) budget.totalInputTokens() + budget.totalOutputTokens(), budget.tokenBudget());
        LangfuseTelemetry.recordFailure(exitReason.name());

        appendConversationMessage(
                LlmClient.Message.user(budget.finalizationInstruction(exitReason)),
                "budget_finalization");
        renderer().stream().println(AnsiStyle.section("⚠️ 执行预算已触发，正在整理部分结果"));

        try {
            updateSystemPromptForTools(baseSystemPrompt, List.of());
            streamRenderer.beginThinking();
            LlmClient.ChatResponse response = AgentExecutionKernel.requestFinalizationTurn(
                    llmClient,
                    conversationHistory,
                    streamRenderer, budget, log, "ReAct budget finalization");
            appendReasoning(reasoningTranscript, response.reasoningContent());

            String responseContent = response.content() == null ? "" : response.content().trim();
            String partialResult = formatPartialResult(description, responseContent);
            conversationHistory.add(LlmClient.Message.assistant(partialResult));
            usageTracker.record(conversationHistory, response, modelKey());
            conversationLedger.appendMessage(
                    "react",
                    "agent",
                    "budget_finalization_response",
                    LlmClient.Message.assistant(response.reasoningContent(), partialResult));
            memoryManager.recordTokenUsage(
                    budget.totalInputTokens(),
                    budget.totalOutputTokens(),
                    budget.totalCachedInputTokens());
            pushStatus(budget, startNanos, "idle");

            if (streamRenderer.hasStreamedOutput()) {
                streamRenderer.finish();
                return new ExecutionOutcome(ExecutionOutcome.budgetExhausted(exitReason, "").reason(),
                        partialResult, returnFinalResponseWhenStreamed ? partialResult : "");
            }
            streamRenderer.clearThinkingPanel();
            return ExecutionOutcome.budgetExhausted(exitReason,
                    formatUserFacingResponse(reasoningTranscript.toString(), partialResult));
        } catch (IOException e) {
            log.error("LLM finalization call failed after ReAct budget exhaustion", e);
            streamRenderer.finish();
            pushStatus(budget, startNanos, "idle");
            return incompleteOutcome(ExecutionOutcome.budgetExhausted(exitReason, "").reason(),
                    formatPartialResult(description, "收尾调用失败：" + e.getMessage()),
                    partialToolResults, streamRenderer);
        }
    }

    private String formatPartialResult(String description, String content) {
        String heading = "⚠️ 部分完成（" + description + "）";
        return content == null || content.isBlank() ? heading : heading + "\n\n" + content;
    }

    /**
     * 清空对话历史并重建基础系统提示，不影响长期记忆条目
     */
    public void clearHistory() {
        autoCompactionManager.clear(conversationHistory);
        usageTracker.invalidate();
        memoryManager.getExternalContextTracker().reset();
        boolean clearedLogged = false;
        if (conversationLedger.isEnabled()) {
            try {
                conversationLedger.appendEventStrict(
                        ConversationLedger.HISTORY_CLEAR_EVENT,
                        "react",
                        "agent",
                        "slash_clear",
                        java.util.Map.of("discardedViewMessages", conversationHistory.size()));
                clearedLogged = true;
            } catch (IOException failure) {
                getTreeSession().block("清空记录写入失败，已暂停树形操作: " + failure.getMessage());
                log.warn("Failed to append history_clear", failure);
            }
        }
        conversationHistory.clear();
        appendConversationMessage(
                LlmClient.Message.system(buildResetSystemPrompt()),
                "history_reset");
        if (clearedLogged) {
            getTreeSession().markClean();
        }
    }

    /**
     * /resume：用以前某个会话的对话替换当前对话。system prompt 按当前项目重新生成，
     * 恢复后的对话会作为检查点写进本次会话记录，所以本次会话之后也能再被恢复。
     */
    public void resumeConversation(String fromSessionId, List<LlmClient.Message> messages) {
        autoCompactionManager.clear(conversationHistory);
        usageTracker.invalidate();
        memoryManager.getExternalContextTracker().reset();
        conversationHistory.clear();
        appendConversationMessage(
                LlmClient.Message.system(buildResetSystemPrompt()),
                "history_reset");
        if (messages != null) {
            conversationHistory.addAll(messages);
        }
        recordRestoredExternalContext(conversationHistory);
        recordViewCheckpoint("resume", Map.of("resumedFrom", fromSessionId == null ? "" : fromSessionId));
        getTreeSession().markDirty("旧 /resume 入口替换了内存对话");
    }

    // === 树形会话：准备、发布和严格提交入口 ===

    public record TreeTurnStart(boolean started, String reason, String turnId, String nodeId,
                                TreeSession.TurnStart sessionStart) {
    }

    public record TreeTurnCompletion(boolean committed, String reason,
                                     SessionTreeIndex.NodeRef node,
                                     SessionTreeIndex.SnapshotRef snapshot,
                                     String snapshotMissingReason) {
    }

    /** 把当前实际发给模型的对话（不含 system）规范化为树检查点消息。 */
    private List<LlmClient.Message> currentViewForCheckpoint() {
        return TreeSession.viewForCheckpoint(conversationHistory);
    }

    private boolean treeTurnMayHaveWrittenFilesFor(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return true;
        }
        String name = toolName.trim().toLowerCase(java.util.Locale.ROOT);
        return !(java.util.Set.of("read_file", "list_dir", "glob_files", "grep_code",
                "search_code", "web_search", "web_fetch", "load_skill", "save_memory")
                .contains(name));
    }

    public TreeTurnStart startTreeTurn(String turnId, String nodeId) {
        if (activeTreeTurn != null) {
            return new TreeTurnStart(false, "上一轮树形任务尚未结束", turnId, nodeId, null);
        }
        TreeSession session = getTreeSession();
        if (!session.available()) {
            return new TreeTurnStart(false, session.unavailableReason(), turnId, nodeId, null);
        }
        if (session.dirty()) {
            trimDanglingToolTail();
        }
        TreeSession.TurnStart start = session.beginTurn(turnId, nodeId,
                currentViewForCheckpoint(),
                memoryManager.getExternalContextTracker().hasExternalContext());
        if (!start.started()) {
            return new TreeTurnStart(false, start.reason(), turnId, nodeId, start);
        }
        if (activeTreeTurn != null) {
            treeTurnToolWrites.clear();
        }
        activeTreeTurn = start;
        treeTurnMayHaveWrittenFiles = false;
        legacyRestoreDuringTurn = false;
        treeTurnToolWrites.clear();
        return new TreeTurnStart(true, "", turnId, nodeId, start);
    }

    /**
     * 记录受控内置写入工具实际写出的普通文件与内容指纹，供之后分支切换时确认
     * PRE→POST 变化确实来自受控工具，而不是仅凭它出现在快照里就推断可删除。
     */
    private void recordTreeToolWrite(ToolExecutionResult toolResult) {
        String name = toolResult.name();
        if (!"write_file".equals(name) && !"edit_file".equals(name)) {
            return;
        }
        try {
            String arguments = toolResult.argumentsJson();
            if (arguments == null || arguments.isBlank()) {
                return;
            }
            com.fasterxml.jackson.databind.JsonNode node = new ObjectMapper().readTree(arguments);
            String rawPath = node.path("path").asText("");
            if (rawPath.isBlank()) {
                return;
            }
            Path root = Path.of(toolRegistry.getProjectPath()).toAbsolutePath().normalize();
            Path target = root.resolve(rawPath).normalize();
            if (!target.startsWith(root) || target.equals(root)) {
                return;
            }
            String relative = root.relativize(target).toString().replace('\\', '/');
            if (com.simplecli.snapshot.SnapshotPathPolicy.isProtected(relative)
                    || !com.simplecli.snapshot.SnapshotPathPolicy.validateRelativePath(relative).isEmpty()) {
                return;
            }
            // 逐段拒绝符号链接或目录联接，避免把链接目标误记为项目文件。
            Path current = root;
            for (Path segment : root.relativize(target)) {
                current = current.resolve(segment);
                if (com.simplecli.snapshot.SnapshotPathPolicy.isSymlinkOrReparse(current)) {
                    return;
                }
            }
            if (!Files.isRegularFile(target)) {
                return;
            }
            byte[] bytes = Files.readAllBytes(target);
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hashed = digest.digest(bytes);
            StringBuilder hex = new StringBuilder();
            for (byte b : hashed) {
                hex.append(String.format("%02x", b));
            }
            treeTurnToolWrites.put(relative, new TreeSession.ToolWrite(relative, hex.toString(), bytes.length));
        } catch (Exception ignored) {
            // 指纹记录失败只会让该路径无法被自动恢复信任，不影响正常对话和工具结果。
        }
    }

    /**
     * 本轮结束后提交节点。只有 COMPLETED 且消息仍配对完整才发布；快照缺失只标记原因，
     * 不影响对话继续和仅对话切换。
     */
    /**
     * 失败轮次可能留下没有结果的工具调用；在新一轮写基准检查点前裁掉未配对尾部，
     * 保留此前仍可验证的前缀，避免把无效工具链带进可恢复视图。
     */
    private void trimDanglingToolTail() {
        java.util.Set<String> pending = new java.util.LinkedHashSet<>();
        int cutAt = conversationHistory.size();
        for (int i = 0; i < conversationHistory.size(); i++) {
            LlmClient.Message message = conversationHistory.get(i);
            if (message == null || "system".equals(message.role())) {
                continue;
            }
            if ("assistant".equals(message.role())) {
                List<LlmClient.ToolCall> calls = message.toolCalls();
                if (calls != null && !calls.isEmpty()) {
                    if (!pending.isEmpty()) {
                        cutAt = Math.min(cutAt, i);
                        break;
                    }
                    for (LlmClient.ToolCall call : calls) {
                        if (call == null || call.id() == null || call.id().isBlank()
                                || pending.contains(call.id())) {
                            cutAt = Math.min(cutAt, i);
                            break;
                        }
                        pending.add(call.id());
                    }
                    if (cutAt < conversationHistory.size()) break;
                } else if (!pending.isEmpty()) {
                    cutAt = Math.min(cutAt, i);
                    break;
                }
            } else if ("tool".equals(message.role())) {
                String id = message.toolCallId();
                if (id == null || id.isBlank() || !pending.remove(id)) {
                    cutAt = Math.min(cutAt, i);
                    break;
                }
            } else if ("user".equals(message.role()) && !pending.isEmpty()) {
                cutAt = Math.min(cutAt, i);
                break;
            }
        }
        if (!pending.isEmpty()) {
            // 从打开最后一组悬空调用之前的最后一条安全消息处截断。
            int lastAssistantWithCalls = -1;
            for (int i = 0; i < cutAt && i < conversationHistory.size(); i++) {
                LlmClient.Message message = conversationHistory.get(i);
                if (message != null && "assistant".equals(message.role())
                        && message.toolCalls() != null && !message.toolCalls().isEmpty()) {
                    lastAssistantWithCalls = i;
                }
            }
            if (lastAssistantWithCalls >= 0) {
                cutAt = Math.min(cutAt, lastAssistantWithCalls);
            }
        }
        if (cutAt < conversationHistory.size()) {
            while (conversationHistory.size() > Math.max(1, cutAt)) {
                conversationHistory.remove(conversationHistory.size() - 1);
            }
            usageTracker.invalidate();
            log.warn("Trimmed dangling/unpaired tool tail before starting a new tree turn");
        }
    }

    public TreeTurnCompletion completeTreeTurn(TreeSession.TurnStart start,
                                               ExecutionOutcome outcome,
                                               SessionTreeIndex.SnapshotRef snapshot) {
        if (start == null || !start.started()) {
            return new TreeTurnCompletion(false, "树形轮次未开始", null, snapshot, "树形轮次未开始");
        }
        if (activeTreeTurn == start) {
            activeTreeTurn = null;
        }
        boolean completed = outcome != null
                && outcome.reason() == ExecutionOutcome.Reason.COMPLETED;
        boolean external = memoryManager.getExternalContextTracker().hasExternalContext()
                || SessionProjection.detectExternal(currentViewForCheckpoint());
        TreeSession.CompleteResult result = getTreeSession().completeTurn(start,
                currentViewForCheckpoint(), completed, external, snapshot,
                legacyRestoreDuringTurn,
                new java.util.ArrayList<>(treeTurnToolWrites.values()));
        if (!completed) {
            if (treeTurnMayHaveWrittenFiles) {
                getTreeSession().invalidateBaseline("未完成轮次改过文件，原工作区基准失效");
            }
            getTreeSession().markDirty("未完成轮次保留了内存上下文");
        } else if (!result.committed()) {
            getTreeSession().invalidateBaseline("轮次完成但节点提交失败: " + result.reason());
            getTreeSession().markDirty("轮次节点提交失败: " + result.reason());
        }
        treeTurnMayHaveWrittenFiles = false;
        legacyRestoreDuringTurn = false;
        treeTurnToolWrites.clear();
        SessionTreeIndex.SnapshotRef effective = result.snapshot() == null
                ? snapshot : result.snapshot();
        String missing = effective == null || !effective.hasPost()
                ? (effective == null || effective.missingReason().isBlank()
                ? "本轮未捕获快照" : effective.missingReason())
                : "";
        return new TreeTurnCompletion(result.committed(), result.reason(), result.node(),
                effective, missing);
    }

    /** 当前模型客户端：分支摘要等辅助只读请求沿用同一份模型配置和取消/预算包装。 */
    public LlmClient getLlmClient() {
        return llmClient;
    }

    /** 记录切换时辅助摘要请求的用量（只更新上下文估算，不改变对话历史）。 */
    public void recordAuxModelUsage(LlmClient.ChatResponse response) {
        if (response == null) {
            return;
        }
        usageTracker.record(conversationHistory, response, modelKey());
    }

    /** 严格写入仅对话切换检查点，写入成功后才替换内存视图。 */
    public TreeSession.SwitchCheckpoint switchConversation(SessionTreeIndex.NodeRef targetRef) {
        return switchConversation(targetRef, null);
    }

    /** 带分支摘要的仅对话切换：摘要挂成目标节点下的独立摘要子节点，原目标视图不变。 */
    public TreeSession.SwitchCheckpoint switchConversationWithSummary(
            SessionTreeIndex.NodeRef targetRef,
            BranchSummaries.SummaryAttachment summary) {
        if (summary == null) {
            return switchConversation(targetRef);
        }
        return switchConversation(targetRef, summary);
    }

    private TreeSession.SwitchCheckpoint switchConversation(SessionTreeIndex.NodeRef targetRef,
                                                            BranchSummaries.SummaryAttachment summary) {
        TreeSession session = getTreeSession();
        if (!session.available()) {
            return new TreeSession.SwitchCheckpoint(false, session.unavailableReason(), "",
                    targetRef, null);
        }
        try {
            SessionTreeIndex index = session.loadIndex();
            if (summary != null && !summary.sourceRef().equals(index.selectedRef())) {
                return new TreeSession.SwitchCheckpoint(false,
                        "生成摘要期间当前节点已变化，已拒绝切换，请重新执行 /switch",
                        "", targetRef, null);
            }
            SessionProjection.Projection projection = index.project(targetRef);
            if (!projection.ok()) {
                return new TreeSession.SwitchCheckpoint(false, "目标节点不可用: " + projection.error(),
                        "", targetRef, projection);
            }
            String operationId = java.util.UUID.randomUUID().toString();
            SessionProjection.Projection effective = projection;
            TreeSession.BranchSummary branchSummary = null;
            if (summary != null) {
                List<LlmClient.Message> combined = BranchSummaries.attachSummary(
                        projection.messages(), summary.summary(), summary.sourceRef(), summary.truncated());
                String capacity = checkSummaryCapacity(combined);
                if (capacity != null) {
                    return new TreeSession.SwitchCheckpoint(false, capacity, operationId, targetRef,
                            projection);
                }
                effective = withSummaryMessages(projection, combined,
                        projection.externalContext() || summary.externalContext());
                branchSummary = new TreeSession.BranchSummary(java.util.UUID.randomUUID().toString(),
                        summary.sourceRef(), summary.summary(), summary.truncated());
            }
            TreeSession.SwitchCheckpoint result = session.appendSwitchCheckpoint(
                    targetRef, effective, false, operationId, branchSummary);
            if (result.success()) {
                applyTreeView(effective.messages(), effective.externalContext());
            }
            return result;
        } catch (IOException | RuntimeException failure) {
            return new TreeSession.SwitchCheckpoint(false, "切换失败: " + failure.getMessage(),
                    "", targetRef, null);
        }
    }

    /** 文件恢复服务确认文件已应用后调用：写严格 tree_switch 检查点并替换内存视图。 */
    public TreeSession.SwitchCheckpoint commitWorkspaceSwitch(SessionTreeIndex.NodeRef targetRef,
                                                             SessionProjection.Projection projection,
                                                             String operationId) {
        return commitWorkspaceSwitch(targetRef, projection, operationId, null);
    }

    /**
     * 联动恢复提交：可选地合入切换前已生成好的同一份分支摘要。
     * 摘要不重新生成，也不提前写检查点；只有最终 tree_switch 检查点写成功后才切换内存视图。
     */
    public TreeSession.SwitchCheckpoint commitWorkspaceSwitch(SessionTreeIndex.NodeRef targetRef,
                                                             SessionProjection.Projection projection,
                                                             String operationId,
                                                             BranchSummaries.SummaryAttachment summary) {
        TreeSession result = getTreeSession();
        if (!result.available()) {
            return new TreeSession.SwitchCheckpoint(false, result.unavailableReason(), operationId,
                    targetRef, projection);
        }
        SessionProjection.Projection effective = projection;
        TreeSession.BranchSummary branchSummary = null;
        if (summary != null) {
            if (projection == null || !projection.ok()) {
                return new TreeSession.SwitchCheckpoint(false,
                        "目标节点视图不可用，无法合入分支摘要", operationId, targetRef, projection);
            }
            List<LlmClient.Message> combined = BranchSummaries.attachSummary(
                    projection.messages(), summary.summary(), summary.sourceRef(), summary.truncated());
            String capacity = checkSummaryCapacity(combined);
            if (capacity != null) {
                return new TreeSession.SwitchCheckpoint(false, capacity, operationId, targetRef,
                        projection);
            }
            effective = withSummaryMessages(projection, combined,
                    projection.externalContext() || summary.externalContext());
            branchSummary = new TreeSession.BranchSummary(java.util.UUID.randomUUID().toString(),
                    summary.sourceRef(), summary.summary(), summary.truncated());
        }
        TreeSession.SwitchCheckpoint checkpoint = result.appendSwitchCheckpoint(
                targetRef, effective, true, operationId, branchSummary);
        if (checkpoint.success()) {
            applyTreeView(effective.messages(), effective.externalContext());
        }
        return checkpoint;
    }

    /** 为加入摘要后的视图复制一份投影；不改动原投影对象。 */
    private static SessionProjection.Projection withSummaryMessages(
            SessionProjection.Projection projection, List<LlmClient.Message> combined,
            boolean externalContext) {
        return new SessionProjection.Projection(true, "", List.copyOf(combined), externalContext,
                projection.title(), projection.historyIncomplete(), projection.detached(),
                projection.warnings());
    }

    /** 目标视图加摘要后不能超过模型上下文窗口；超了直接失败，不静默删除目标原文。 */
    private String checkSummaryCapacity(List<LlmClient.Message> combined) {
        int window = Math.max(8_000, llmClient == null ? 128_000 : llmClient.maxContextWindow());
        int systemTokens = conversationHistory.isEmpty() ? 0
                : com.simplecli.memory.TokenBudget.estimateMessageTokens(conversationHistory.get(0));
        int tokens = systemTokens
                + com.simplecli.memory.TokenBudget.estimateMessagesTokens(combined);
        int limit = Math.max(4_000, window - 4_096);
        if (tokens > limit) {
            return "目标视图加入摘要后约 " + tokens + " tokens，超过模型上下文窗口 " + window
                    + "；不能为放入摘要删除目标原文，请改用直接切换";
        }
        return null;
    }

    public TreeSession.ResumePlan prepareTreeResume(String selector) {
        TreeSession session = getTreeSession();
        return session.prepareResume(session.historyDirectory(), selector);
    }

    public TreeSession.SwitchCheckpoint applyTreeResume(TreeSession.ResumePlan plan) {
        TreeSession session = getTreeSession();
        if (!session.available()) {
            return new TreeSession.SwitchCheckpoint(false, session.unavailableReason(), "",
                    plan == null ? null : plan.targetRef(), plan == null ? null : plan.projection());
        }
        TreeSession.SwitchCheckpoint result = session.appendResumeCheckpoint(
                plan, java.util.UUID.randomUUID().toString());
        if (result.success() && plan != null && plan.projection() != null) {
            applyTreeView(plan.projection().messages(), plan.projection().externalContext());
        }
        return result;
    }

    public void invalidateTreeBaseline(String reason) {
        getTreeSession().invalidateBaseline(reason);
    }

    /** 严格检查点写入成功后才替换内存视图，避免先清旧授权再假装切换。 */
    private void applyTreeView(List<LlmClient.Message> messages, boolean externalContext) {
        autoCompactionManager.clear(conversationHistory);
        usageTracker.invalidate();
        memoryManager.getExternalContextTracker().reset();
        conversationHistory.clear();
        appendConversationMessage(
                LlmClient.Message.system(buildResetSystemPrompt()),
                "history_reset");
        if (messages != null) {
            conversationHistory.addAll(messages);
        }
        recordRestoredExternalContext(conversationHistory);
        if (externalContext) {
            memoryManager.getExternalContextTracker().record("tree_restored_external");
        }
        getTreeSession().markClean();
    }

    /** 恢复的对话里读过网页、浏览器、MCP 或 curl 结果时，照样暂停自动写记忆。 */
    private void recordRestoredExternalContext(List<LlmClient.Message> messages) {
        com.simplecli.memory.ExternalContextTracker tracker = memoryManager.getExternalContextTracker();
        for (LlmClient.Message message : messages) {
            if ("user".equals(message.role())
                    && message.content() != null
                    && message.content().contains("<resource server=\"")) {
                tracker.record("mcp_resource_mention");
            }
            if (message.toolCalls() == null) {
                continue;
            }
            for (LlmClient.ToolCall toolCall : message.toolCalls()) {
                if (toolCall == null || toolCall.function() == null) {
                    continue;
                }
                String name = toolCall.function().name();
                if (!tracker.recordToolResult(name)
                        && "execute_command".equals(name)
                        && toolCall.function().arguments() != null
                        && RESTORED_WEB_COMMAND.matcher(toolCall.function().arguments()).find()) {
                    tracker.record("execute_command(curl/wget)");
                }
            }
        }
    }

    /**
     * 压缩、清理和恢复会原地改写发给模型的对话，单靠逐条追加的消息无法还原，
     * 所以把改写后的完整对话记一份。图片在下一轮本来就会被省略，这里不保存图片数据。
     */
    private void recordViewCheckpoint(String source, Map<String, Object> extra) {
        if (!conversationLedger.isEnabled()) {
            return;
        }
        conversationLedger.appendEvent(
                ConversationLedger.VIEW_CHECKPOINT_EVENT, "react", "agent", source,
                viewCheckpointMetadata(extra));
    }

    /**
     * 严格写入视图检查点：写失败抛出 IOException，供压缩提交在失败时恢复内存中的原始历史。
     */
    private void recordViewCheckpointStrict(String source, Map<String, Object> extra) throws IOException {
        recordViewCheckpointStrictReturningSequence(source, extra);
    }

    private long recordViewCheckpointStrictReturningSequence(String source,
                                                             Map<String, Object> extra)
            throws IOException {
        if (!conversationLedger.isEnabled()) {
            return -1L;
        }
        return conversationLedger.appendEventStrictReturningSequence(
                ConversationLedger.VIEW_CHECKPOINT_EVENT, "react", "agent", source,
                viewCheckpointMetadata(extra));
    }

    private Map<String, Object> viewCheckpointMetadata(Map<String, Object> extra) {
        List<LlmClient.Message> messages = conversationHistory.stream()
                .skip(1)
                .map(LlmClient.Message::withoutImageContent)
                .toList();
        Map<String, Object> metadata = new java.util.LinkedHashMap<>();
        if (extra != null) {
            metadata.putAll(extra);
        }
        metadata.put("messages", messages);
        metadata.put("externalContext", memoryManager.getExternalContextTracker().hasExternalContext());
        return metadata;
    }

    /**
     * 手动压缩当前 ReAct 对话历史，不等待上下文窗口阈值触发。
     */
    public CompactionResult compactHistoryNow() {
        long beforeTokens = estimateCurrentContextTokens();
        int beforeMessages = conversationHistory.size();
        List<LlmClient.Message> snapshot = List.copyOf(conversationHistory);
        try {
            AutoCompactionManager.Result result = autoCompactionManager.compactNow(conversationHistory);
            CompactionReport report = result.report();
            if (result.compacted()) {
                usageTracker.invalidate();
                long afterTokens = estimateCurrentContextTokens();
                Map<String, Object> metadata = compactionMetadata(CompactionReason.MANUAL, null,
                        report, "full_summary", beforeTokens, afterTokens, 0,
                        beforeMessages, conversationHistory.size());
                Map<String, Object> viewExtra = compactionViewExtra(CompactionReason.MANUAL, null, report);
                long checkpointSequence;
                try {
                    checkpointSequence = recordViewCheckpointStrictReturningSequence(
                            "manual_compaction", viewExtra);
                } catch (IOException persistenceFailure) {
                    restoreHistory(snapshot);
                    log.warn("manual compaction checkpoint failed; restored original history", persistenceFailure);
                    return new CompactionResult(false, beforeTokens, estimateCurrentContextTokens(),
                            "保存会话检查点失败: " + persistenceFailure.getMessage());
                }
                if (checkpointSequence >= 0 && getTreeSession().available()) {
                    TreeSession.CompleteResult compactionNode = getTreeSession().commitIdleCompaction(
                            checkpointSequence, currentViewForCheckpoint(),
                            memoryManager.getExternalContextTracker().hasExternalContext());
                    if (!compactionNode.committed() && !compactionNode.reason().contains("没有可附加")) {
                        getTreeSession().markDirty("手动压缩节点提交失败: " + compactionNode.reason());
                    }
                }
                appendCompactionEventBestEffort("manual", metadata);
                LangfuseTelemetry.recordCompaction(CompactionReason.MANUAL,
                        report == null ? "full_summary" : report.strategy(),
                        beforeTokens, afterTokens, report != null && report.splitTurn(),
                        report == null ? 0L : report.durationMs(), true);
                return new CompactionResult(true, beforeTokens, afterTokens, null);
            }
            String failure = report == null ? null : report.failureReason();
            if (failure != null && !failure.contains("no older turns")) {
                LangfuseTelemetry.recordCompaction(CompactionReason.MANUAL,
                        report.strategy() == null ? "none" : report.strategy(),
                        beforeTokens, estimateCurrentContextTokens(), false,
                        report.durationMs(), false);
            }
            return new CompactionResult(false, beforeTokens, estimateCurrentContextTokens(), null);
        } catch (Exception e) {
            restoreHistory(snapshot);
            log.warn("manual conversationHistory compaction failed", e);
            return new CompactionResult(false, beforeTokens, estimateCurrentContextTokens(), e.getMessage());
        }
    }

    private void restoreHistory(List<LlmClient.Message> snapshot) {
        conversationHistory.clear();
        conversationHistory.addAll(snapshot);
        usageTracker.invalidate();
    }

    public record CompactionResult(boolean compacted, long beforeTokens, long afterTokens, String error) {
    }

    /** 当前状态栏快照：ctx 表示下一轮请求仍会携带的上下文估算，不含累计 in/out 用量。 */
    public StatusInfo currentStatus(String phase) {
        String normalizedPhase = phase == null || phase.isBlank() ? "idle" : phase;
        String model = llmClient == null ? "—" : com.simplecli.config.ModelCatalog.statusName(llmClient.getProviderName(), llmClient.getModelName());
        long contextWindow = llmClient == null ? 0L : llmClient.maxContextWindow();
        boolean hitl = Boolean.TRUE.equals(hitlEnabledSupplier.get());
        long contextTokens = estimateCurrentContextTokens();
        if ("idle".equals(normalizedPhase)) {
            return StatusInfo.idle(model, contextWindow, contextTokens, hitl).withSessionMode(sessionModeSupplier.get());
        }
        return StatusInfo.active(model, contextWindow, contextTokens, hitl, normalizedPhase)
                .withSessionMode(sessionModeSupplier.get());
    }

    /**
     * 将记忆上下文注入到 system prompt 中（替换 conversationHistory[0]）
     */
    private void updateSystemPromptWithMemory(String memoryContext, String taskContext) {
        String prompt = buildSystemPrompt(memoryContext);
        if (taskContext != null && !taskContext.isBlank())
            prompt += "\n\n## Current Task Context\n\n" + taskContext;
        LlmClient.Message systemMessage = LlmClient.Message.system(prompt);
        if (!systemMessage.equals(conversationHistory.get(0))) {
            conversationHistory.set(0, systemMessage);
            // system prompt 变了，上一轮供应商用量里包含的旧前缀不再适用。
            usageTracker.invalidate();
        }
        conversationLedger.appendMessage(
                "react", "agent", "memory_context_refresh", systemMessage);
    }

    private void updateSystemPromptForTools(String baseSystemPrompt, List<LlmClient.Tool> tools) {
        String names = tools == null ? "" : tools.stream().map(LlmClient.Tool::name)
                .collect(java.util.stream.Collectors.joining(", "));
        LlmClient.Message system = LlmClient.Message.system(llmClient.supportsTools()
                ? PromptAssembler.withToolAvailability(baseSystemPrompt, names) : baseSystemPrompt);
        if (system.equals(conversationHistory.get(0))) return;
        conversationHistory.set(0, system);
        // 工具暴露变化会改变 system prompt，旧 usage 锚点随之失效。
        usageTracker.invalidate();
        conversationLedger.appendMessage("react", "agent", "tool_exposure_refresh", system);
    }

    private String buildSystemPrompt(String memoryContext) {
        return promptAssembler.assemble(PromptMode.AGENT, PromptContext.builder()
                .projectMemoryContext(buildProjectMemoryContext())
                .memoryContext(memoryContext)
                .externalContext(buildExternalContext())
                .skillIndex(buildSkillIndex())
                .toolsEnabled(llmClient == null || llmClient.supportsTools())
                .build());
    }

    /**
     * 清空或恢复会话后立即展示/记录的 system prompt。
     * 与每轮请求前的工具可用性刷新保持同一形态，避免空闲状态把静态工具目录算进上下文、
     * 导致刚清理完的占用看起来反而比运行中更高；真正发起请求时仍会按本轮策略再刷新一次。
     */
    private String buildResetSystemPrompt() {
        String prompt = buildSystemPrompt("");
        if (llmClient == null || !llmClient.supportsTools()) {
            return prompt;
        }
        String toolNames = toolRegistry.getToolDefinitions().stream()
                .map(LlmClient.Tool::name)
                .collect(java.util.stream.Collectors.joining(", "));
        return PromptAssembler.withToolAvailability(prompt, toolNames);
    }

    private void maybeCompactHistory(TokenUsageRecorder usageRecorder) {
        int trigger = effectiveTriggerTokens();//压缩阈值
        int beforeMessages = conversationHistory.size();
        long beforeTokens = estimateCurrentContextTokens();
        List<LlmClient.Message> snapshot = List.copyOf(conversationHistory);
        try {
            int estimatedContext = (int) Math.min(Integer.MAX_VALUE, beforeTokens);
            AutoCompactionManager.Result result =
                    autoCompactionManager.compactIfNeeded(conversationHistory, trigger, estimatedContext,
                            usageRecorder);
            CompactionReport report = result.report();
            boolean changed = result.clearedToolResults() > 0 || result.compacted();
            if (changed) {
                usageTracker.invalidate();
                long afterTokens = estimateCurrentContextTokens();
                Map<String, Object> viewExtra = compactionViewExtra(CompactionReason.THRESHOLD, null, report);
                try {
                    recordViewCheckpointStrict("automatic_compaction", viewExtra);
                } catch (IOException persistenceFailure) {
                    restoreHistory(snapshot);
                    log.warn("automatic compaction checkpoint failed; restored original history",
                            persistenceFailure);
                    return;
                }
                if (result.clearedToolResults() > 0) {
                    Map<String, Object> metadata = compactionMetadata(CompactionReason.THRESHOLD, null,
                            report, "tool_result_clearing", beforeTokens, afterTokens, 0,
                            beforeMessages, conversationHistory.size());
                    metadata.put("clearedToolResults", result.clearedToolResults());
                    appendCompactionEventBestEffort("automatic:tool_result_clearing", metadata);
                    LangfuseTelemetry.recordCompaction(CompactionReason.THRESHOLD, "tool_result_clearing",
                            beforeTokens, afterTokens, false, 0L, true);
                    renderer().stream().println("🧹 上下文增长，已清理 " + result.clearedToolResults()
                            + " 条较早的工具结果（保留最近几条；需要时可重新调用工具或读回卸载文件）。");
                }
                if (result.compacted()) {
                    String strategyName = report == null || report.strategy() == null
                            ? result.strategy().name().toLowerCase()
                            : report.strategy();
                    Map<String, Object> metadata = compactionMetadata(CompactionReason.THRESHOLD, null,
                            report, strategyName, beforeTokens, afterTokens, 0,
                            beforeMessages, conversationHistory.size());
                    appendCompactionEventBestEffort(
                            "automatic:" + result.strategy().name().toLowerCase(), metadata);
                    LangfuseTelemetry.recordCompaction(CompactionReason.THRESHOLD, strategyName,
                            beforeTokens, afterTokens, report != null && report.splitTurn(),
                            report == null ? 0L : report.durationMs(), true);
                    String strategy = result.strategy() == AutoCompactionManager.Strategy.SESSION_MEMORY
                            ? "会话记忆摘要"
                            : "完整对话摘要";
                    renderer().stream().println("📦 上下文接近窗口上限，已通过" + strategy + "压缩后继续。");
                }
            } else if (report != null && report.failureReason() != null) {
                LangfuseTelemetry.recordCompaction(CompactionReason.THRESHOLD,
                        report.strategy() == null ? "none" : report.strategy(),
                        beforeTokens, estimateCurrentContextTokens(), false,
                        report.durationMs(), false);
            }
        } catch (Exception e) {
            restoreHistory(snapshot);
            log.warn("conversationHistory compaction failed", e);
        }
    }

    /** 溢出恢复提交：先严格写视图检查点（失败抛出以便控制器回滚），再尽力写压缩元数据事件。 */
    private void commitRecoveryReact(CompactionReport report, CompactionReason reason, String trigger,
                                     int contextTokensBefore, int contextTokensAfter, int attempts,
                                     int beforeMessages) throws IOException {
        Map<String, Object> viewExtra = compactionViewExtra(reason, trigger, report);
        recordViewCheckpointStrict("overflow_recovery", viewExtra);
        Map<String, Object> metadata = compactionMetadata(reason, trigger, report,
                report == null || report.strategy() == null ? "none" : report.strategy(),
                contextTokensBefore, contextTokensAfter, attempts,
                beforeMessages, conversationHistory.size());
        appendCompactionEventBestEffort("overflow_recovery", metadata);
    }

    private Map<String, Object> compactionViewExtra(CompactionReason reason, String trigger,
                                                    CompactionReport report) {
        Map<String, Object> extra = new java.util.LinkedHashMap<>();
        extra.put("reason", reason.wireName());
        if (trigger != null) {
            extra.put("trigger", trigger);
        }
        if (report != null) {
            extra.put("strategy", report.strategy() == null ? "none" : report.strategy());
            extra.put("splitTurn", report.splitTurn());
            if (report.firstKeptMessageId() != null) {
                extra.put("firstKeptMessageId", report.firstKeptMessageId());
            }
        }
        return extra;
    }

    /**
     * 构造压缩事件元数据：既有字段保持兼容（before/afterMessages、before/afterTokens），
     * 同时记录原因、策略、切分轮次、首条保留消息稳定 ID、双摘要正文、耗时与恢复尝试次数。
     * 摘要正文只写入本地会话记录，不进入外部遥测。
     */
    private static Map<String, Object> compactionMetadata(
            CompactionReason reason, String trigger, CompactionReport report, String strategy,
            long tokensBefore, long tokensAfter, int attempts, int beforeMessages, int afterMessages) {
        Map<String, Object> metadata = new java.util.LinkedHashMap<>();
        metadata.put("reason", reason.wireName());
        metadata.put("strategy", strategy == null ? "none" : strategy);
        metadata.put("tokensBefore", tokensBefore);
        metadata.put("tokensAfter", tokensAfter);
        metadata.put("beforeTokens", tokensBefore);
        metadata.put("afterTokens", tokensAfter);
        metadata.put("beforeMessages", beforeMessages);
        metadata.put("afterMessages", afterMessages);
        metadata.put("splitTurn", report != null && report.splitTurn());
        metadata.put("firstKeptMessageId",
                report == null || report.firstKeptMessageId() == null ? "" : report.firstKeptMessageId());
        metadata.put("historySummary",
                report == null || report.historySummary() == null ? "" : report.historySummary());
        metadata.put("turnPrefixSummary",
                report == null || report.turnPrefixSummary() == null ? "" : report.turnPrefixSummary());
        metadata.put("durationMs", report == null ? 0L : report.durationMs());
        metadata.put("recoveryAttempts", attempts);
        metadata.put("historyTokensBefore", report == null ? 0 : report.tokensBefore());
        metadata.put("historyTokensAfter", report == null ? 0 : report.tokensAfter());
        if (trigger != null) {
            metadata.put("trigger", trigger);
        }
        return metadata;
    }

    private void appendCompactionEventBestEffort(String source, Map<String, Object> metadata) {
        try {
            conversationLedger.appendEventStrict("compaction", "react", "agent", source, metadata);
        } catch (IOException e) {
            // 视图检查点已经提交，模型看到的上下文与可恢复状态一致；元数据事件写失败只记日志。
            log.warn("compaction metadata event append failed after checkpoint commit", e);
        }
    }

    private void reportAutomaticallySavedFacts(String submittedUserInput) {
        List<com.simplecli.memory.MemoryEntry> saved = memoryManager.extractFactsFromUserTurn(submittedUserInput);
        if (!saved.isEmpty()) {
            renderer().stream().println("💾 自动提取并保存 " + saved.size()
                    + " 条项目事实（待核实；可用 /memory list 查看和删除）。");
        }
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
            usageTracker.invalidate();
            log.info("Pruned historical image payloads before new ReAct turn: messages={}, images={}",
                    messageCount, imageCount);
        }
    }

    private void injectPendingLspDiagnostics() {
        LspDiagnosticReport report = toolRegistry.flushPendingLspDiagnostics();
        if (report == null || report.isEmpty()) {
            return;
        }
        appendConversationMessage(
                LlmClient.Message.user(report.promptText()),
                "lsp_diagnostics");
        renderer().stream().println(report.displayText());
        log.info("Injected LSP diagnostics into ReAct conversation");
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

    /** 重复检测命中时提醒模型换思路；只提醒，不拦截工具。 */
    private void appendRunawayReminder(String reminder) {
        appendConversationMessage(LlmClient.Message.user(reminder), "runaway_reminder");//提醒模型
        renderer().stream().println(AnsiStyle.subtle("  ↻ 检测到重复的工具调用，已提醒模型换个思路"));
    }

    /** load_skill 成功后，同一轮下一次 LLM 请求前就把 Skill 正文追加进历史。 */
    private void appendLoadedSkillMessage(String skills) {
        if (!skills.isEmpty()) {
            appendConversationMessage(LlmClient.Message.user(skills), "skill_injection");
        }
    }

    private String buildExternalContext() {
        if (!memoryManager.getContextProfile().mcpResourceIndexEnabled()) {
            return "";
        }
        try {
            String context = externalContextSupplier.get();
            return context == null ? "" : context.trim();
        } catch (Exception e) {
            log.warn("Failed to build external context", e);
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

    /**
     * 获取对话历史（用于调试）
     */
    public List<LlmClient.Message> getConversationHistory() {
        return new ArrayList<>(conversationHistory);
    }

    public ConversationLedger getConversationLedger() {
        return conversationLedger;
    }

    /**
     * 获取记忆管理器
     */
    public MemoryManager getMemoryManager() {
        return memoryManager;
    }

    /** 用户输入里展开的 MCP resource 正文同样是外部内容，按会话记一次来源。 */
    private void recordExpandedMcpResources(String userInput, String submittedUserInput) {
        if (userInput == null || userInput.equals(submittedUserInput)) {
            return;
        }
        if (userInput.contains("<resource server=\"")) {
            memoryManager.getExternalContextTracker().record("mcp_resource_mention");
        }
    }

    /**
     * 自动写记忆路径：用户说“记住 + 复用已登录 Chrome”时直接保存一条登录态偏好。站点域名取自
     * 最近上下文，可能来自网页或 MCP 结果，所以会话接触过外部内容时跳过，交给模型按用户原文
     * 调用 save_memory（显式保存会在 metadata 里记录外部上下文来源）。
     */
    private void storeExplicitBrowserMemoryHint(String userInput) {
        if (memoryManager.blocksAutomaticMemory()) {
            log.info("Skip automatic browser-login memory hint: session has external context {}",
                    memoryManager.getExternalContextTracker().sources());
            return;
        }
        List<String> recentTexts = conversationHistory.stream()
                .map(LlmClient.Message::content)
                .filter(content -> content != null && !content.isBlank())
                .toList();
        String fact = ExplicitMemoryHints.browserLoginFact(userInput, recentTexts);
        if (fact != null && !fact.isBlank()) {
            memoryManager.storeFact(fact, "global");
        }
    }

    public String getContextStatus() {
        com.simplecli.context.ContextProfile profile = memoryManager.getContextProfile();
        int window = profile.maxContextWindow();
        int triggerTokens = effectiveTriggerTokens();
        int triggerPercent = window > 0 ? (int) Math.round(triggerTokens * 100.0 / window) : 0;

        // 分类估算 token 占用
        int systemTokens = 0, userTokens = 0, assistantTokens = 0, toolTokens = 0;
        int systemCount = 0, userCount = 0, assistantCount = 0, toolCount = 0;
        for (LlmClient.Message msg : conversationHistory) {
            int t = com.simplecli.memory.TokenBudget.estimateMessagesTokens(java.util.List.of(msg));
            switch (msg.role()) {
                case "system" -> { systemTokens += t; systemCount++; }
                case "user" -> { userTokens += t; userCount++; }
                case "assistant" -> { assistantTokens += t; assistantCount++; }
                case "tool" -> { toolTokens += t; toolCount++; }
            }
        }
        int messagesTokens = userTokens + assistantTokens + toolTokens;
        int toolsSchemaTokens = estimateToolsSchemaTokens();
        int total = systemTokens + messagesTokens + toolsSchemaTokens;
        double ratio = window > 0 ? (double) total / window : 0;
        int triggerRemaining = Math.max(0, triggerTokens - total);

        StringBuilder sb = new StringBuilder();
        sb.append(String.format("📊 Context Usage   %s   window: %s%n",
                modelLabel(), formatTokens(window)));
        sb.append("\n  ").append(progressBar(ratio, 30))
                .append(String.format("  %d%%  (%s / %s)%n",
                        (int) Math.round(ratio * 100), formatTokens(total), formatTokens(window)));
        sb.append("\n  当前占用细分:\n");
        sb.append(formatLine("System prompt",      systemTokens,    window, systemCount));
        sb.append(formatLine("Tools schema",       toolsSchemaTokens, window, -1));
        sb.append(formatLine("Conversation",       messagesTokens, window,
                userCount + assistantCount + toolCount));
        sb.append("    ─────────────────────────────────\n");
        sb.append(String.format("    合计:              %8s  (%4.1f%%)%n",
                formatTokens(total), ratio * 100));
        sb.append(String.format("%n  压缩阈值: %s (%d%%)   距压缩还有: %s%n",
                formatTokens(triggerTokens), triggerPercent, formatTokens(triggerRemaining)));
        int clearTrigger = autoCompactionManager.toolResultClearTriggerTokens(triggerTokens);
        sb.append("  旧工具结果清理: ")
                .append(clearTrigger > 0
                        ? formatTokens(clearTrigger) + " 触发，保留最近 "
                                + autoCompactionManager.toolResultClearingConfig().keepRecent() + " 条"
                        : "关闭")
                .append("\n");
        sb.append("  自动压缩: ")
                .append(autoCompactionManager.isSessionMemoryEnabled()
                        ? "Session Memory 优先，完整摘要回退"
                        : "完整摘要（Session Memory 实验开关关闭）")
                .append("\n");
        sb.append("  MCP resources 自动索引: ")
                .append(profile.mcpResourceIndexEnabled() ? "开启" : "关闭（window 不足 32k）")
                .append("\n");
        sb.append("  prompt cache: ").append(profile.promptCacheMode()).append("\n");
        sb.append("\n");
        sb.append(memoryManager.getSystemStatus());
        return sb.toString();
    }

    private String modelLabel() {
        if (llmClient == null) return "(no model)";
        return llmClient.getModelName() + " (" + llmClient.getProviderName() + ")";
    }

    private int estimateToolsSchemaTokens() {
        try {
            return com.simplecli.memory.MemoryEntry.estimateTokens(
                    new ObjectMapper().writeValueAsString(toolRegistry.getToolDefinitions()));
        } catch (Exception e) {
            return 0;
        }
    }

    private long estimateCurrentContextTokens() {
        int toolsSchemaTokens = estimateToolsSchemaTokens();
        return Math.max(0L, usageTracker.estimate(conversationHistory, toolsSchemaTokens,
                com.simplecli.memory.TokenBudget::estimateMessagesTokens));
    }

    private void logRequestContext(String scope, List<LlmClient.Tool> tools) {
        if (!log.isInfoEnabled()) {
            return;
        }
        int systemTokens = 0;
        int userTokens = 0;
        int assistantTokens = 0;
        int toolMessageTokens = 0;
        int imageParts = 0;
        int messages = 0;
        StringBuilder imageDetails = new StringBuilder();
        for (int messageIndex = 0; messageIndex < conversationHistory.size(); messageIndex++) {
            LlmClient.Message msg = conversationHistory.get(messageIndex);
            messages++;
            int tokens = com.simplecli.memory.TokenBudget.estimateMessagesTokens(List.of(msg));
            imageParts += msg.imagePartCount();
            appendImageDetails(imageDetails, msg, messageIndex);
            switch (msg.role()) {
                case "system" -> systemTokens += tokens;
                case "user" -> userTokens += tokens;
                case "assistant" -> assistantTokens += tokens;
                case "tool" -> toolMessageTokens += tokens;
                default -> {
                }
            }
        }
        int toolsSchemaTokens = 0;
        int toolCount = tools == null ? 0 : tools.size();
        if (tools != null && !tools.isEmpty()) {
            try {
                toolsSchemaTokens = com.simplecli.memory.MemoryEntry.estimateTokens(
                        new ObjectMapper().writeValueAsString(tools));
            } catch (Exception e) {
                log.debug("Failed to estimate tools schema tokens", e);
            }
        }
        int estimatedTotal = systemTokens + userTokens + assistantTokens + toolMessageTokens + toolsSchemaTokens;
        log.info("LLM request context [{}]: messages={}, images={}, systemTokens={}, userTokens={}, assistantTokens={}, toolMessageTokens={}, tools={}, toolsSchemaTokens={}, estimatedTotal={}",
                scope, messages, imageParts, systemTokens, userTokens, assistantTokens, toolMessageTokens,
                toolCount, toolsSchemaTokens, estimatedTotal);
        if (!imageDetails.isEmpty()) {
            log.info("LLM request images [{}]: {}", scope, imageDetails);
        }
    }

    private void appendImageDetails(StringBuilder sb, LlmClient.Message msg, int messageIndex) {
        if (msg == null || !msg.hasContentParts()) {
            return;
        }
        for (int partIndex = 0; partIndex < msg.contentParts().size(); partIndex++) {
            LlmClient.ContentPart part = msg.contentParts().get(partIndex);
            if (part == null || !part.isImage()) {
                continue;
            }
            if (!sb.isEmpty()) {
                sb.append("; ");
            }
            String payload = "image_url".equals(part.type()) ? part.imageUrl() : part.imageBase64();
            sb.append("#").append(messageIndex)
                    .append(".").append(partIndex)
                    .append(" role=").append(msg.role())
                    .append(" type=").append(part.type())
                    .append(" mime=").append(part.mimeType() == null ? "-" : part.mimeType())
                    .append(" payloadChars=").append(payload == null ? 0 : payload.length())
                    .append(" sha256=").append(shortSha256(payload));
        }
    }

    private String shortSha256(String value) {
        if (value == null || value.isBlank()) {
            return "-";
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 6);
        } catch (NoSuchAlgorithmException e) {
            return "unavailable";
        }
    }

    private static String formatLine(String label, int tokens, int window, int count) {
        double pct = window > 0 ? (double) tokens / window * 100 : 0;
        String countLabel = count >= 0 ? String.format("  [%d 条]", count) : "";
        return String.format("    %-18s %8s  (%4.1f%%)%s%n",
                label + ":", formatTokens(tokens), pct, countLabel);
    }

    private static String progressBar(double ratio, int width) {
        ratio = Math.max(0, Math.min(1, ratio));
        int filled = (int) Math.round(ratio * width);
        StringBuilder bar = new StringBuilder("[");
        for (int i = 0; i < width; i++) {
            bar.append(i < filled ? '█' : '░');
        }
        bar.append("]");
        return bar.toString();
    }

    private static String formatTokens(int tokens) {
        if (tokens >= 1_000_000) return String.format("%.1fM", tokens / 1_000_000.0);
        if (tokens >= 1_000)     return String.format("%.1fk", tokens / 1_000.0);
        return String.valueOf(tokens);
    }

    /**
     * 获取工具注册表（用于同步项目路径等配置）
     */
    public ToolRegistry getToolRegistry() {
        return toolRegistry;
    }

    /** 把当前预算/耗时/HITL 状态推送给 renderer 状态栏。 */
    private void pushStatus(AgentBudget budget, long startNanos, String phase) {
        try {
            String model = llmClient == null ? "—" : com.simplecli.config.ModelCatalog.statusName(llmClient.getProviderName(), llmClient.getModelName());
            long totalTokens = budget == null ? 0L
                    : (long) budget.totalInputTokens() + budget.totalOutputTokens();
            long contextWindow = llmClient == null ? 0L : llmClient.maxContextWindow();
            boolean hitl = Boolean.TRUE.equals(hitlEnabledSupplier.get());
            long elapsed = (System.nanoTime() - startNanos) / 1_000_000L;
            String cost = budget == null ? null : TokenUsageFormatter.estimatedCostCny(
                    llmClient,
                    budget.totalInputTokens(),
                    budget.totalOutputTokens(),
                    budget.totalCachedInputTokens());
            renderer().updateStatus(StatusInfo.tokens(
                    model,
                    contextWindow,
                    estimateCurrentContextTokens(),
                    budget == null ? 0L : budget.totalInputTokens(),
                    budget == null ? 0L : budget.totalOutputTokens(),
                    budget == null ? 0L : budget.totalCachedInputTokens(),
                    cost,
                    hitl,
                    elapsed,
                    phase == null || phase.isBlank()
                            ? (totalTokens > 0 || elapsed > 0 ? "running" : "idle")
                            : phase).withSessionMode(sessionModeSupplier.get()));
        } catch (Exception e) {
            log.debug("status push failed", e);
        }
    }

    private void appendReasoning(StringBuilder reasoningTranscript, String reasoningContent) {
        if (reasoningContent == null || reasoningContent.isBlank()) {
            return;
        }
        if (!reasoningTranscript.isEmpty()) {
            reasoningTranscript.append("\n\n");
        }
        reasoningTranscript.append(reasoningContent.trim());
    }

    private void emitToolResultSummary(ToolExecutionResult result) {
        if (result == null || result.name() == null) {
            return;
        }
        String resultText = result.result() == null ? "" : result.result();
        if (resultText.startsWith("🛡️ 工具调用已拒绝")) {
            renderer().stream().println(AnsiStyle.subtle("  → " + resultText));
            return;
        }
        String summary = switch (result.name()) {
            case "web_search" -> webSearchSummary(result);
            case "web_fetch" -> webFetchSummary(result);
            default -> "";
        };
        if (!summary.isBlank()) {
            renderer().stream().println(AnsiStyle.subtle("  → " + summary));
        }
    }

    private String webSearchSummary(ToolExecutionResult result) {
        String text = result.result() == null ? "" : result.result();
        boolean stepSearch = isStepSearchResult(text);
        if (text.startsWith("搜索失败") || text.startsWith("⚠️") || text.startsWith("🛡️")
                || text.contains("未找到相关结果")) {
            return compactOneLine(text, 120);
        }
        long count = text.lines().filter(line -> line.matches("^\\d+\\.\\s+.*")).count();
        String query = extractJsonArg(result.argumentsJson(), "query");
        String label = query.isBlank() ? "搜索结果" : "搜索 \"" + query + "\"";
        if (stepSearch) {
            label = "StepSearch · " + label;
        }
        return count > 0
                ? label + " 返回 " + count + " 条结果"
                : label + " 已返回结果";
    }

    private String webFetchSummary(ToolExecutionResult result) {
        String text = result.result() == null ? "" : result.result();
        boolean stepSearch = isStepSearchResult(text);
        String url = extractJsonArg(result.argumentsJson(), "url");
        String target = url.isBlank() ? "页面" : compactOneLine(url.replaceFirst("^https?://", ""), 80);
        String verb = stepSearch ? "StepSearch · 抓取 " : "抓取 ";
        if (text.startsWith("抓取失败") || text.startsWith("❌") || text.startsWith("🛡️")) {
            return verb + target + " 失败: " + compactOneLine(text, 100);
        }
        String title = text.lines()
                .filter(line -> line.startsWith("📄 标题:"))
                .map(line -> line.substring("📄 标题:".length()).trim())
                .findFirst()
                .orElse("");
        String length = text.lines()
                .filter(line -> line.startsWith("📏 正文"))
                .findFirst()
                .orElse("");
        if (!title.isBlank() && !length.isBlank()) {
            return verb + target + " 完成: " + title + " · " + length.replace("📏 ", "");
        }
        if (!title.isBlank()) {
            return verb + target + " 完成: " + title;
        }
        return verb + target + " 完成";
    }

    private boolean isStepSearchResult(String text) {
        return text != null && text.startsWith("🔍 [StepSearch]")
                || text != null && text.startsWith("🌐 [StepSearch]");
    }

    private String extractJsonArg(String json, String key) {
        if (json == null || json.isBlank() || key == null || key.isBlank()) {
            return "";
        }
        try {
            return new ObjectMapper().readTree(json).path(key).asText("");
        } catch (Exception e) {
            return "";
        }
    }

    private String compactOneLine(String text, int maxLength) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String value = text.replace("\r\n", "\n")
                .replace('\r', '\n')
                .lines()
                .map(String::trim)
                .filter(line -> !line.isEmpty())
                .findFirst()
                .orElse("")
                .replaceAll("\\s+", " ");
        return value.length() > maxLength ? value.substring(0, Math.max(0, maxLength - 3)) + "..." : value;
    }

    private void appendConversationMessage(LlmClient.Message message, String source) {
        conversationHistory.add(message);
        conversationLedger.appendMessage("react", "agent", source, message);
    }

    private void recordCompaction(String source, int beforeMessages, long beforeTokens) {
        conversationLedger.appendEvent(
                "compaction",
                "react",
                "agent",
                source,
                java.util.Map.of(
                        "beforeMessages", beforeMessages,
                        "afterMessages", conversationHistory.size(),
                        "beforeTokens", beforeTokens,
                        "afterTokens", estimateCurrentContextTokens()));
    }

    private String formatUserFacingResponse(String reasoningContent, String answer) {
        String normalizedReasoning = reasoningContent == null ? "" : reasoningContent.trim();
        String normalizedAnswer = answer == null ? "" : answer.trim();

        if (!renderer().rendersReasoning() || normalizedReasoning.isEmpty()) {
            return normalizedAnswer;
        }
        if (normalizedAnswer.isEmpty()) {
            return "🧠 思考过程:\n" + normalizedReasoning;
        }
        return "🧠 思考过程:\n" + normalizedReasoning + "\n\n▪ " + normalizedAnswer;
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

    /**
     * 流式输出渲染器，将 reasoning_content 与 content 分区展示。
     *
     * 服务器可能把 reasoning_content 切成多段下发，甚至在 content 开始之后追加 reasoning；
     * 终端是线性的，无法回头修改已写出的文字。渲染策略：
     *
     * 1. 在 content 出现之前，只要 reasoning 有实质内容（非空白），就立刻流式打印在"🧠 思考过程"下
     *    同一次用户输入只打印一次"🧠 思考过程"标题；工具调用后的后续推理继续归在同一块下
     * 2. 仅空白的 reasoning delta 会先暂存，不触发标题——避免出现"空的思考过程"
     * 3. content 一出现就收尾 reasoning 区，用低调标记进入正文并流式输出 content
     * 4. 如果 content 启动之后又收到 reasoning（服务器把思考内容追加在答案之后），
     *    缓冲到 lateReasoning，最终在 finish() 用"🧠 补充思考"标题独立展示，不会污染回复区
     */
    private static final class StreamRenderer implements LlmClient.StreamListener {
        private final Renderer renderer;
        private final PrintStream boundOut;  // null 表示延迟读取 System.out（保持旧测试兼容）
        private final StringBuilder pendingReasoning = new StringBuilder();
        private final StringBuilder visibleReasoning = new StringBuilder();
        private final StringBuilder lateReasoning = new StringBuilder();
        private final StringBuilder currentContent = new StringBuilder();
        private TerminalMarkdownRenderer reasoningRenderer;
        private TerminalMarkdownRenderer contentRenderer;
        private boolean reasoningHeadingPrinted;
        private boolean reasoningStarted;
        private boolean contentStarted;
        private boolean thinkingQuotePrinted;
        private boolean streamedOutput;

        StreamRenderer() {
            this.renderer = null;
            this.boundOut = null;
        }

        StreamRenderer(Renderer renderer) {
            this.renderer = renderer;
            this.boundOut = renderer == null ? null : renderer.stream();
        }

        private PrintStream out() {
            return boundOut != null ? boundOut : System.out;
        }

        private boolean hasThinkingPanel() {
            return renderer != null && renderer.supportsThinkingPanel();
        }

        private boolean rendersReasoning() {
            return renderer == null || renderer.rendersReasoning();
        }

        private void beginThinking() {
            if (hasThinkingPanel()) {
                renderer.beginThinking("Thinking");
            }
        }

        private void clearThinkingPanel() {
            if (hasThinkingPanel()) {
                renderer.endThinking();
                pendingReasoning.setLength(0);
            }
        }

        @Override
        public void onReasoningDelta(String delta) {
            if (delta == null || delta.isEmpty()) {
                return;
            }
            if (!rendersReasoning()) {
                return;
            }
            if (contentStarted) {
                // content 已开始，无法回头；缓冲到"补充思考"
                lateReasoning.append(delta);
                return;
            }
            visibleReasoning.append(delta);
            if (hasThinkingPanel()) {
                pendingReasoning.append(delta);
                if (pendingReasoning.toString().isBlank()) {
                    return;
                }
                renderer.appendThinking(pendingReasoning.toString());
                pendingReasoning.setLength(0);
                reasoningStarted = true;
                return;
            }
            if (!reasoningStarted) {
                pendingReasoning.append(delta);
                if (pendingReasoning.toString().isBlank()) {
                    return;  // 还没攒出实质内容，等
                }
                if (!containsLineBreak(pendingReasoning)) {
                    return;  // 避免先打印一个空标题，等有完整行或迭代切换时再 flush
                }
                printReasoningHeadingIfNeeded();
                reasoningRenderer = newMarkdownRenderer();
                reasoningRenderer.append(pendingReasoning.toString());
                pendingReasoning.setLength(0);
                reasoningStarted = true;
                streamedOutput = true;
            } else {
                if (hasThinkingPanel()) {
                    renderer.appendThinking(delta);
                } else {
                    reasoningRenderer.append(delta);
                }
            }
            out().flush();
        }

        @Override
        public void onContentDelta(String delta) {
            if (delta == null || delta.isEmpty()) {
                return;
            }
            currentContent.append(delta);// 保留当前文本内容
            //首次收到正文时初始化 Markdown 渲染器……
            if (!contentStarted) {
                if (hasThinkingPanel()) {
                    finishThinkingPanelAndPrintQuote();
                } else if (reasoningStarted && reasoningRenderer != null) {
                    reasoningRenderer.finish();
                    out().println();
                } else if (pendingReasoning.length() > 0 && !pendingReasoning.toString().isBlank()) {
                    printReasoningHeadingIfNeeded();
                    TerminalMarkdownRenderer r = newMarkdownRenderer();
                    r.append(pendingReasoning.toString());
                    r.finish();
                    out().println();
                    pendingReasoning.setLength(0);
                    reasoningStarted = true;
                }
                out().print(AnsiStyle.answerMarker() + " ");
                contentRenderer = newMarkdownRenderer();
                contentStarted = true;
                streamedOutput = true;
            }
            // 交给 Markdown 渲染
            contentRenderer.append(delta);
            if (renderer != null) {
                renderer.appendAssistantContentDelta(delta);
            }
            out().flush();
        }

        private boolean hasStreamedOutput() {
            return streamedOutput;
        }

        private void resetBetweenIterations() {
            currentContent.setLength(0);
            if (hasThinkingPanel()) {
                finishThinkingPanelAndPrintQuote();
            }
            if (reasoningRenderer != null) {
                reasoningRenderer.finish();
                reasoningRenderer = null;
            } else if (!hasThinkingPanel()) {
                flushPendingReasoning();
            }
            if (contentRenderer != null) {
                contentRenderer.finish();
                contentRenderer = null;
            }
            if (renderer != null) {
                renderer.finishAssistantContent();
            }
            String late = lateReasoning.toString().trim();
            if (rendersReasoning() && !late.isEmpty()) {
                out().println();
                out().println(AnsiStyle.heading("🧠 补充思考"));
                TerminalMarkdownRenderer r = newMarkdownRenderer();
                r.append(late);
                r.finish();
                lateReasoning.setLength(0);
                streamedOutput = true;
            }
            pendingReasoning.setLength(0);
            visibleReasoning.setLength(0);
            reasoningStarted = false;
            contentStarted = false;
            thinkingQuotePrinted = false;
            if (streamedOutput) {
                out().println();
            }
        }

        private void finish() {
            if (hasThinkingPanel()) {
                finishThinkingPanelAndPrintQuote();
            }
            if (reasoningRenderer != null) {
                reasoningRenderer.finish();
            } else if (!hasThinkingPanel()) {
                flushPendingReasoning();
            }
            if (contentRenderer != null) {
                contentRenderer.finish();
            }
            if (renderer != null) {
                renderer.finishAssistantContent();
            }
            String late = lateReasoning.toString().trim();
            if (rendersReasoning() && !late.isEmpty()) {
                out().println();
                out().println(AnsiStyle.heading("🧠 补充思考"));
                TerminalMarkdownRenderer r = newMarkdownRenderer();
                r.append(late);
                r.finish();
                lateReasoning.setLength(0);
                streamedOutput = true;
            }
            if (streamedOutput) {
                out().println();
            }
        }

        private boolean containsLineBreak(CharSequence content) {
            for (int i = 0; i < content.length(); i++) {
                char ch = content.charAt(i);
                if (ch == '\n' || ch == '\r') {
                    return true;
                }
            }
            return false;
        }

        private void flushPendingReasoning() {
            String pending = pendingReasoning.toString();
            if (pending.isBlank()) {
                pendingReasoning.setLength(0);
                return;
            }
            printReasoningHeadingIfNeeded();
            TerminalMarkdownRenderer renderer = newMarkdownRenderer();
            renderer.append(pending);
            renderer.finish();
            pendingReasoning.setLength(0);
            streamedOutput = true;
        }

        private TerminalMarkdownRenderer newMarkdownRenderer() {
            if (renderer != null) {
                return new TerminalMarkdownRenderer(out(), renderer::terminalColumns);
            }
            return new TerminalMarkdownRenderer(out());
        }

        private void finishThinkingPanelAndPrintQuote() {
            if (!hasThinkingPanel()) {
                return;
            }
            if (pendingReasoning.length() > 0 && !pendingReasoning.toString().isBlank()) {
                renderer.appendThinking(pendingReasoning.toString());
            }
            renderer.endThinking();
            pendingReasoning.setLength(0);
            printThinkingQuoteIfNeeded();
        }

        private void printThinkingQuoteIfNeeded() {
            if (thinkingQuotePrinted) {
                return;
            }
            if (!rendersReasoning()) {
                return;
            }
            String reasoning = visibleReasoning.toString()
                    .replace("\r\n", "\n")
                    .replace('\r', '\n')
                    .trim();
            if (reasoning.isEmpty()) {
                return;
            }
            out().println(AnsiStyle.thinking("Thinking..."));
            for (String line : reasoning.split("\\R+")) {
                String normalized = line.replaceAll("\\s+", " ").trim();
                if (!normalized.isEmpty()) {
                    out().println(AnsiStyle.subtle("│ " + normalized));
                }
            }
            out().println();
            thinkingQuotePrinted = true;
            streamedOutput = true;
        }

        private void printReasoningHeadingIfNeeded() {
            if (!reasoningHeadingPrinted) {
                if (!rendersReasoning()) {
                    return;
                }
                out().println(AnsiStyle.heading("🧠 思考过程"));
                reasoningHeadingPrinted = true;
            }
        }
    }
}
