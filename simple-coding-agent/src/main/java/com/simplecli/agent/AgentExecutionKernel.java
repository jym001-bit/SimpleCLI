package com.simplecli.agent;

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
     * ②请求一次模型轮（取消与异常都先过门），无工具调用就是最终正文 ③带工具调用的轮次先回灌
     * 助手消息，再经网关执行工具、把结果回填。每个阶段的具体动作由应用侧 {@link LoopBody} 实现。
     */
    public static <T> T runLoop(LlmClient client,
                                List<LlmClient.Message> messages,
                                LlmClient.StreamListener streamHandler,
                                AgentBudget budget,
                                Logger logger,
                                String operation,
                                LoopBody<T> body) {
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
            try {
                IterationPreparation preparation = body.prepareIteration(iteration);
                ModelTurn modelTurn = requestModelTurn(
                        client,
                        messages,
                        preparation.tools(),
                        streamHandler,
                        budget,
                        logger,
                        operation + " iteration=" + iteration);
                if (modelTurn.cancelled()) {
                    return body.cancelledDuringModelTurn();
                }
                LlmClient.ChatResponse response = modelTurn.response();
                if (response.hasToolCalls()) {
                    body.beforeToolExecution(iteration, response);
                    List<ToolExecutionResult> toolResults =
                            executeToolCalls(response.toolCalls(), preparation.gateway());
                    body.afterToolExecution(iteration, toolResults);
                    continue;
                }
                return body.finalResponse(response);
            } catch (IOException failure) {
                return body.modelIoFailure(failure);
            } catch (RuntimeException failure) {
                return body.executionError(failure);
            }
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
     * （ReAct 是 ExecutionOutcome，Plan 单任务和 Team Worker 迁移时再各自给出）。
     * 内核只负责次序、取消与预算门、模型请求生命周期和经网关的工具调度。
     */
    public interface LoopBody<T> {
        /** ① 本轮上下文维护（LSP 诊断注入、历史压缩）与工具清单。 */
        IterationPreparation prepareIteration(int iteration);

        /** ① 预算或硬轮数耗尽：做一次不暴露工具的收尾并整理部分结果。 */
        T budgetExhausted(AgentBudget.ExitReason exitReason);

        /** 取消（进入本轮之前或准入时）。 */
        T cancelledBeforeIteration();

        /** 取消（模型响应到达时已被取消，响应不进入对话）。 */
        T cancelledDuringModelTurn();

        /** ② 模型不再调用工具，给出最终正文。 */
        T finalResponse(LlmClient.ChatResponse response);

        /** ② 模型请求 IO 失败（应用侧再判一次取消态决定文案）。 */
        T modelIoFailure(IOException failure);

        /** 循环内的运行时异常：应用侧决定转成错误结果还是按旧入口语义原样抛出。 */
        T executionError(RuntimeException failure);

        /** ③ 助手消息带工具调用：追加消息、渲染、记预算（内核随后经网关执行这批调用）。 */
        void beforeToolExecution(int iteration, LlmClient.ChatResponse response);

        /** ③ 工具结果回灌对话、Skill 注入、图片消息、停滞提醒。 */
        void afterToolExecution(int iteration, List<ToolExecutionResult> toolResults);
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
