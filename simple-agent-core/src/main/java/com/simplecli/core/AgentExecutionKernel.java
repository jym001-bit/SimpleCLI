package com.simplecli.core;

import com.simplecli.llm.ContextOverflowClassifier;
import com.simplecli.llm.LlmClient;
import com.simplecli.llm.LlmTraceLogger;
import com.simplecli.ai.runtime.CancellationContext;
import org.slf4j.Logger;

import java.io.IOException;
import java.util.List;
import java.util.Objects;

/**
 * Shared runtime boundary for one policy-owned model turn and the reactive loop around it.
 *
 * <p>{@link #runLoop} owns the iteration ordering all execution modes share: the cancellation and
 * budget gates, the model request lifecycle, and tool dispatch through {@link ToolGateway}. Each
 * mode (ReAct, then Plan tasks and Team workers) supplies a {@link LoopBody} with the app-side
 * behavior of every phase; the kernel never depends on tool-registry internals.</p>
 */
public final class AgentExecutionKernel {
    private AgentExecutionKernel() {}

    /** Admit one policy iteration and make its budget/cancellation transition atomically. */
    public static IterationAdmission admitIteration(AgentBudget budget) {
        Objects.requireNonNull(budget, "budget");
        if (CancellationContext.isCancelled()) {
            return new IterationAdmission(IterationState.CANCELLED, budget.iteration(), null);
        }
        AgentBudget.ExitReason exitReason = budget.check();
        if (exitReason != AgentBudget.ExitReason.WITHIN_BUDGET) {
            return new IterationAdmission(IterationState.BUDGET_EXHAUSTED, budget.iteration(), exitReason);
        }
        return new IterationAdmission(IterationState.READY, budget.beginIteration(), exitReason);
    }
    //检查取消、管理一次模型请求
    public static ModelTurn requestModelTurn(
            LlmClient client,
            List<LlmClient.Message> messages,
            List<LlmClient.Tool> tools,
            LlmClient.StreamListener streamHandler,
            AgentBudget budget,
            Logger logger,
            String operation) throws IOException {
        Objects.requireNonNull(client, "client");
        Objects.requireNonNull(messages, "messages");
        Objects.requireNonNull(budget, "budget");
        Objects.requireNonNull(logger, "logger");
        Objects.requireNonNull(operation, "operation");

        if (CancellationContext.isCancelled()) {
            return new ModelTurn(null, true);
        }

        LlmClient.ChatResponse response;
        try {
            response = requestAndAccount(client, messages, tools, streamHandler, budget, logger, operation);
        } catch (IOException failure) {
            if (CancellationContext.isCancelled()) return new ModelTurn(null, true);
            throw failure;
        }
        return CancellationContext.isCancelled()
                ? new ModelTurn(null, true)
                : new ModelTurn(response, false);
    }

    /**
     * Make exactly one tool-free, best-effort request after a policy has exhausted its budget.
     *
     * <p>Unlike a normal turn this neither admits another iteration nor applies cancellation gates:
     * all three existing finalizers preserve the partial response even if cancellation races with
     * finalization. Provider cancellation/IO exceptions still propagate to the caller. The caller
     * retains result formatting, conversation recording, aggregate usage and UI cleanup.</p>
     */
    public static LlmClient.ChatResponse requestFinalizationTurn(
            LlmClient client,
            List<LlmClient.Message> messages,
            LlmClient.StreamListener streamHandler,
            AgentBudget budget,
            Logger logger,
            String operation) throws IOException {
        Objects.requireNonNull(client, "client");
        Objects.requireNonNull(messages, "messages");
        Objects.requireNonNull(budget, "budget");
        Objects.requireNonNull(logger, "logger");
        Objects.requireNonNull(operation, "operation");
        return requestAndAccount(client, messages, List.of(), streamHandler, budget, logger, operation);
    }
    //发请求、统计用量、记录日志 记录累计token用量
    private static LlmClient.ChatResponse requestAndAccount(
            LlmClient client, List<LlmClient.Message> messages, List<LlmClient.Tool> tools,
            LlmClient.StreamListener streamHandler, AgentBudget budget, Logger logger,
            String operation) throws IOException {
        LlmClient.ChatResponse response = client.chat(messages, tools, streamHandler);
        // The provider has already spent these tokens even if cancellation arrived during the call.
        budget.recordTokens(response.inputTokens(), response.outputTokens(), response.cachedInputTokens());
        LlmTraceLogger.logReasoning(logger, operation, client, response.reasoningContent());
        return response;
    }
    //工具调用
    /**
     * Send model-decided tool calls through the app-provided gateway, which owns permission
     * checks, argument validation and actual dispatch. Results keep their original call IDs.
     */
    public static List<ToolExecutionResult> executeToolCalls(
            List<LlmClient.ToolCall> toolCalls,
            ToolGateway gateway) {
        Objects.requireNonNull(gateway, "gateway");
        if (toolCalls == null || toolCalls.isEmpty()) return List.of();
        List<ToolInvocation> invocations = toolCalls.stream()
                .map(call -> new ToolInvocation(call.id(), call.function().name(), call.function().arguments()))
                .toList();
        return gateway.execute(invocations);
    }

    /**
     * 共享的执行循环次序：①检查取消与预算准入，再由应用侧维护上下文并给出工具清单
     * ②请求一次模型轮（取消先过门），无工具调用就是最终正文 ③带工具调用的轮次先按
     * 原始批次记一次工具预算，再回灌助手消息，经网关执行工具、把结果回填。每个阶段的具体动作由应用侧 {@link LoopBody}
     * 实现；模型请求的 IOException 和循环内的运行时异常不在这里分派——转成结果还是原样
     * 抛出属于各模式的失败策略，由调用方自己的 catch 决定。
     */
    public static <T> T runLoop(LlmClient client,
                                List<LlmClient.Message> messages,
                                LlmClient.StreamListener streamHandler,
                                AgentBudget budget,
                                Logger logger,
                                String operation,
                                LoopBody<T> body) throws IOException {
        Objects.requireNonNull(body, "body");
        while (true) {
            if (CancellationContext.isCancelled() || Thread.currentThread().isInterrupted()) {
                return body.cancelledBeforeIteration();
            }
            IterationAdmission admission = admitIteration(budget);
            if (admission.state() == IterationState.CANCELLED) {
                return body.cancelledBeforeIteration();
            }
            if (admission.state() == IterationState.BUDGET_EXHAUSTED) {
                return body.budgetExhausted(admission.exitReason());
            }
            int iteration = admission.iteration();
            IterationPreparation preparation = body.prepareIteration(iteration);
            ModelTurn modelTurn = requestModelTurnWithRecovery(
                    client,
                    messages,
                    preparation,
                    streamHandler,
                    budget,
                    logger,
                    operation + " iteration=" + iteration,
                    iteration,
                    body);
            if (modelTurn.cancelled()) {
                return body.cancelledDuringModelTurn();
            }
            LlmClient.ChatResponse response = modelTurn.response();
            // 成功拿到响应说明本轮模型调用已有进展，各模式在这里重置溢出恢复状态。
            body.modelTurnAccepted(iteration, response);
            if (response.hasToolCalls()) {
                // 按模型返回的原始工具批次记一次预算（整个批次一条记录，不是按工具数计费）。
                budget.recordToolCalls(response.toolCalls());
                body.beforeToolExecution(iteration, response);
                body.afterToolExecution(iteration, executeToolCalls(response.toolCalls(), preparation.gateway()));
                continue;
            }
            if (body.continueAfterResponse(iteration, response)) continue;
            return body.finalResponse(iteration, response);
        }
    }

    /** 每次独立模型请求最多允许一次“压缩后重试”，防止恢复逻辑自身形成死循环。 */
    private static final int MAX_RECOVERY_ATTEMPTS_PER_REQUEST = 1;

    /**
     * 执行一次模型请求，并在明确属于上下文溢出（或可恢复的输出截断）时询问 LoopBody 是否已修复上下文。
     *
     * <p>三条边界：</p>
     * <ul>
     *   <li>已经向流式监听器交付过任何增量文本时不再重试，避免重复输出；</li>
     *   <li>重试不重新进入迭代（不调用 {@code admitIteration}，不重复记录工具预算），只是同一轮模型请求再发一次；</li>
     *   <li>普通网络/鉴权/限流/400 参数错误不会进入这里，仍按原路径抛出或由供应商重试策略处理。</li>
     * </ul>
     */
    private static <T> ModelTurn requestModelTurnWithRecovery(
            LlmClient client,
            List<LlmClient.Message> messages,
            IterationPreparation preparation,
            LlmClient.StreamListener streamHandler,
            AgentBudget budget,
            Logger logger,
            String operation,
            int iteration,
            LoopBody<T> body) throws IOException {
        int recoveryAttempts = 0;
        while (true) {
            if (CancellationContext.isCancelled()) {
                return new ModelTurn(null, true);
            }
            DeliveredOutputListener tracked = new DeliveredOutputListener(streamHandler);
            LlmClient.ChatResponse response;
            try {
                response = requestAndAccount(
                        client, messages, preparation.tools(), tracked, budget, logger, operation);
            } catch (IOException failure) {
                if (CancellationContext.isCancelled()) {
                    return new ModelTurn(null, true);
                }
                if (tracked.delivered() || !ContextOverflowClassifier.isContextOverflow(failure)) {
                    throw failure;
                }
                ContextRecoveryDecision decision = body.recoverFromModelFailure(
                        iteration, ContextRecoveryTrigger.CONTEXT_OVERFLOW, failure);
                if (CancellationContext.isCancelled()) {
                    return new ModelTurn(null, true);
                }
                if (decision == null || decision.action() == ContextRecoveryDecision.Action.NOT_HANDLED) {
                    throw failure;
                }
                if (decision.action() == ContextRecoveryDecision.Action.FAILED) {
                    throw decision.failure() != null
                            ? decision.failure()
                            : new IOException("上下文溢出恢复失败", failure);
                }
                if (recoveryAttempts >= MAX_RECOVERY_ATTEMPTS_PER_REQUEST) {
                    throw new IOException(
                            "上下文溢出恢复失败：已完成一次压缩重试后仍然超出模型上下文窗口。"
                                    + "请减少输入或切换到更大上下文窗口的模型。", failure);
                }
                recoveryAttempts++;
                continue;
            }
            if (CancellationContext.isCancelled()) {
                return new ModelTurn(null, true);
            }
            // 只有明确标记为长度截断、没有工具调用（协议状态安全）且尚未向用户输出任何增量时才尝试恢复。
            if (response.truncated() && !response.hasToolCalls() && !tracked.delivered()) {
                ContextRecoveryDecision decision = body.recoverFromModelFailure(
                        iteration, ContextRecoveryTrigger.TRUNCATED_RESPONSE,
                        new IOException("模型输出因长度限制被截断"));
                if (CancellationContext.isCancelled()) {
                    return new ModelTurn(null, true);
                }
                if (decision != null && decision.action() == ContextRecoveryDecision.Action.RETRY) {
                    if (recoveryAttempts >= MAX_RECOVERY_ATTEMPTS_PER_REQUEST) {
                        throw new IOException(
                                "模型输出截断恢复失败：已完成一次压缩重试后输出仍被截断。");
                    }
                    recoveryAttempts++;
                    continue;
                }
                if (decision != null && decision.action() == ContextRecoveryDecision.Action.FAILED) {
                    throw decision.failure() != null
                            ? decision.failure()
                            : new IOException("模型输出截断恢复失败");
                }
                // NOT_HANDLED：保持既有行为，把截断的响应交给 finalResponse。
            }
            return new ModelTurn(response, false);
        }
    }

    /** 包装流式监听器，只观察是否真的向消费者交付过非空增量，不改变任何回调行为。 */
    private static final class DeliveredOutputListener implements LlmClient.StreamListener {
        private final LlmClient.StreamListener delegate;
        private boolean delivered;

        private DeliveredOutputListener(LlmClient.StreamListener delegate) {
            this.delegate = delegate == null ? LlmClient.StreamListener.NO_OP : delegate;
        }

        @Override
        public void onReasoningDelta(String delta) {
            if (delegate != LlmClient.StreamListener.NO_OP && delta != null && !delta.isEmpty()) {
                delivered = true;
            }
            delegate.onReasoningDelta(delta);
        }

        @Override
        public void onContentDelta(String delta) {
            if (delegate != LlmClient.StreamListener.NO_OP && delta != null && !delta.isEmpty()) {
                delivered = true;
            }
            delegate.onContentDelta(delta);
        }

        private boolean delivered() {
            return delivered;
        }
    }

    /** 权限检查、参数校验和工具调度都由应用侧实现（TurnToolPolicy + ToolRegistry）。 */
    @FunctionalInterface
    public interface ToolGateway {
        List<ToolExecutionResult> execute(List<ToolInvocation> invocations);
    }

    /** 一轮迭代暴露给模型的工具清单和执行这批调用的网关，网关闭包捕获应用侧的工具策略。 */
    public record IterationPreparation(List<LlmClient.Tool> tools, ToolGateway gateway) {
        public IterationPreparation {
            Objects.requireNonNull(tools, "tools");
            Objects.requireNonNull(gateway, "gateway");
        }
    }

    /**
     * 循环每个阶段的具体动作由应用侧实现，返回值 {@code T} 是该模式的执行结果类型
     * （ReAct 是 ExecutionOutcome，Plan 单任务是 TaskRunResult，Team Worker 迁移时再给出）。
     * 内核只负责次序、取消与预算门、模型请求生命周期和经网关的工具调度；失败转结果
     * 还是原样抛出由调用方的 catch 决定，不设钩子。
     */
    public interface LoopBody<T> {
        /** A mode may retain a completed response and continue for newly arrived user input. */
        default boolean continueAfterResponse(int iteration, LlmClient.ChatResponse response) { return false; }

        /** ① 本轮上下文维护（LSP 诊断注入、历史压缩）与工具清单。 */
        IterationPreparation prepareIteration(int iteration);

        /** ① 预算或硬轮数耗尽：做一次不暴露工具的收尾并整理部分结果。 */
        T budgetExhausted(AgentBudget.ExitReason exitReason);

        /** 取消（进入本轮之前或准入时）。 */
        T cancelledBeforeIteration();

        /** 取消（模型响应到达时已被取消，响应不进入对话）。 */
        T cancelledDuringModelTurn();

        /** ② 模型不再调用工具，给出最终正文。 */
        T finalResponse(int iteration, LlmClient.ChatResponse response);

        /** ③ 助手消息带工具调用：追加消息、渲染（预算由内核在本分支统一记录，随后经网关执行这批调用）。 */
        void beforeToolExecution(int iteration, LlmClient.ChatResponse response);

        /** ③ 工具结果回灌对话、Skill 注入、图片消息、停滞提醒。 */
        void afterToolExecution(int iteration, List<ToolExecutionResult> toolResults);

        /**
         * 成功拿到一次模型响应（即将进入工具分支或最终回答）时调用。
         * 各模式用它重置“本轮已尝试溢出恢复”状态并更新用量跟踪。
         */
        default void modelTurnAccepted(int iteration, LlmClient.ChatResponse response) {
        }

        /**
         * 模型请求失败或响应被长度截断时调用，由各模式决定是否压缩上下文并重试。
         * 默认不处理，保持原有失败/截断行为。
         */
        default ContextRecoveryDecision recoverFromModelFailure(
                int iteration, ContextRecoveryTrigger trigger, IOException failure) {
            return ContextRecoveryDecision.notHandled();
        }
    }

    public record ModelTurn(LlmClient.ChatResponse response, boolean cancelled) {
        public ModelTurn {
            if (!cancelled && response == null) {
                throw new IllegalArgumentException("a non-cancelled model turn requires a response");
            }
        }
    }

    public enum IterationState { READY, BUDGET_EXHAUSTED, CANCELLED }

    public record IterationAdmission(IterationState state, int iteration, AgentBudget.ExitReason exitReason) {
        public IterationAdmission {
            Objects.requireNonNull(state, "state");
            if (state == IterationState.READY && exitReason != AgentBudget.ExitReason.WITHIN_BUDGET) {
                throw new IllegalArgumentException("ready iteration requires WITHIN_BUDGET");
            }
            if (state == IterationState.BUDGET_EXHAUSTED
                    && (exitReason == null || exitReason == AgentBudget.ExitReason.WITHIN_BUDGET)) {
                throw new IllegalArgumentException("budget exit requires an exit reason");
            }
        }
    }
}
