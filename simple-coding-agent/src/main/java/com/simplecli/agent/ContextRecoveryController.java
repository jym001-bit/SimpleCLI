package com.simplecli.agent;

import com.simplecli.ai.runtime.CancellationContext;
import com.simplecli.context.CompactionReason;
import com.simplecli.context.CompactionSettings;
import com.simplecli.core.ContextRecoveryDecision;
import com.simplecli.core.ContextRecoveryTrigger;
import com.simplecli.llm.LlmClient;
import com.simplecli.memory.AutoCompactionManager;
import com.simplecli.memory.CompactionReport;
import com.simplecli.memory.TokenBudget;
import com.simplecli.memory.TokenUsageRecorder;
import com.simplecli.observability.LangfuseTelemetry;

import java.io.IOException;
import java.util.List;
import java.util.Objects;

/**
 * 被动上下文溢出恢复的状态机与执行流程，三种执行模式共用。
 *
 * <p>状态转换：</p>
 * <pre>
 *   IDLE --(模型调用失败且确认为上下文溢出)--> 尝试一次强制压缩
 *     压缩并持久化成功 --> 等待重试响应（PENDING）
 *       重试成功（模型给出有效响应）--> IDLE，记录 recovery_success=true
 *       重试仍溢出/截断 --> FAILED，提示“已完成一次压缩重试后仍然超出”，记录 recovery_success=false
 *     压缩失败或持久化失败 --> 恢复原始 history，FAILED，记录 recovery_success=false
 * </pre>
 *
 * <p>“是否已经尝试过”的状态只属于当前任务/循环体：每个 ReAct run、每个 Plan 任务、
 * 每个 Team worker 任务都会创建新的控制器；模型切换或拿到有效模型响应（有进展）时重置。
 * 因此不会跨任务、跨 SubAgent 共享，也不会在同一个失败点上无限重试。</p>
 *
 * <p>恢复只压缩/清理上下文并重发刚才失败的模型请求；不会重新执行任何已经完成的工具调用，
 * 因为失败响应从未写入对话历史，工具结果仍在历史里原样保留。</p>
 */
final class ContextRecoveryController {

    interface RecoveryHost {
        List<LlmClient.Message> history();

        CompactionSettings settings();

        String modelKey();

        /** 当前上下文占用估算（含 system/tools）。 */
        int estimateContextTokens();

        /** 主动压缩阈值，用来判断仅清理旧工具结果是否已经足够。 */
        int triggerTokens();

        AutoCompactionManager compactionManager();

        /** 恢复期间摘要调用的 token 用量交给当前任务预算记录。 */
        TokenUsageRecorder tokenUsageRecorder();

        void invalidateUsage();

        /**
         * 把恢复结果写入会话记录。实现方必须在真正提交前保证失败可抛出 IOException；
         * 抛出后控制器会恢复原始 history。
         */
        void commitRecovery(CompactionReport report, CompactionReason reason, String trigger,
                            int contextTokensBefore, int contextTokensAfter, int attempts,
                            int beforeMessages) throws IOException;

        /** 重试前重置流式渲染器/思考状态，避免界面残留。 */
        void prepareRetry();
    }

    private boolean attempted;
    private String modelKey;
    private int attempts;
    private boolean recoveryPending;

    /** 模型切换时清空旧的溢出恢复状态。 */
    void syncModel(String currentModelKey) {
        if (!Objects.equals(modelKey, currentModelKey)) {
            modelKey = currentModelKey;
            attempted = false;
            attempts = 0;
            recoveryPending = false;
        }
    }

    /** 每次新的独立任务（新的 run / 任务）开始时调用。 */
    void onNewTask(String currentModelKey) {
        modelKey = currentModelKey;
        attempted = false;
        attempts = 0;
        recoveryPending = false;
    }

    /** 模型成功给出响应（有进展）时重置尝试标记；若刚做过恢复则记录恢复成功指标。 */
    void onModelTurnAccepted() {
        if (recoveryPending) {
            LangfuseTelemetry.recordOverflowRecovery(attempts, true);
            recoveryPending = false;
        }
        attempted = false;
        attempts = 0;
    }

    ContextRecoveryDecision recover(ContextRecoveryTrigger trigger, IOException failure, RecoveryHost host) {
        syncModel(host.modelKey());
        CompactionSettings settings = host.settings();
        if (settings == null || !settings.overflowRecoveryEnabled()) {
            return ContextRecoveryDecision.notHandled();
        }
        if (CancellationContext.isCancelled() || Thread.currentThread().isInterrupted()) {
            return ContextRecoveryDecision.notHandled();
        }
        boolean truncated = trigger == ContextRecoveryTrigger.TRUNCATED_RESPONSE;
        if (attempted) {
            // 已经做过一次压缩重试仍然失败：停止自动恢复，给出可理解的错误。
            recoveryPending = false;
            LangfuseTelemetry.recordOverflowRecovery(attempts, false);
            return ContextRecoveryDecision.failed(new IOException(
                    "上下文溢出恢复失败：已完成一次压缩重试后仍然"
                            + (truncated ? "输出被长度上限截断" : "超出模型上下文窗口")
                            + "。请减少输入或切换到更大上下文窗口的模型。"));
        }
        attempted = true;
        attempts = 1;

        List<LlmClient.Message> snapshot = List.copyOf(host.history());
        int beforeContext = Math.max(0, host.estimateContextTokens());
        int beforeHistory = TokenBudget.estimateMessagesTokens(host.history());
        long startNanos = System.nanoTime();

        AutoCompactionManager.Result result;
        try {
            result = host.compactionManager().forceCompact(host.history(), CompactionReason.OVERFLOW,
                    host.tokenUsageRecorder());
        } catch (RuntimeException e) {
            restore(host, snapshot);
            long duration = elapsedMillis(startNanos);
            LangfuseTelemetry.recordCompaction(CompactionReason.OVERFLOW, "none",
                    beforeContext, beforeContext, false, duration, false);
            LangfuseTelemetry.recordOverflowRecovery(attempts, false);
            return ContextRecoveryDecision.failed(new IOException(
                    "上下文溢出恢复失败：压缩过程异常（" + safeMessage(e) + "）", e));
        }

        CompactionReport report = result.report();
        boolean summaryCompacted = result.compacted();
        boolean clearedOnly = !summaryCompacted && result.clearedToolResults() > 0;
        if (summaryCompacted || clearedOnly) {
            host.invalidateUsage();
            int afterContext = Math.max(0, host.estimateContextTokens());
            if (clearedOnly) {
                // 仅清理旧工具结果也改变了模型可见上下文；只有降到主动阈值以下才值得重试。
                int triggerTokens = host.triggerTokens();
                if (afterContext >= triggerTokens) {
                    restore(host, snapshot);
                    long duration = elapsedMillis(startNanos);
                    LangfuseTelemetry.recordCompaction(CompactionReason.OVERFLOW, "none",
                            beforeContext, beforeContext, false, duration, false);
                    LangfuseTelemetry.recordOverflowRecovery(attempts, false);
                    return ContextRecoveryDecision.failed(new IOException(
                            "上下文溢出恢复失败：" + failureDetail(report)));
                }
                int afterHistory = TokenBudget.estimateMessagesTokens(host.history());
                report = new CompactionReport(true, CompactionReason.OVERFLOW, "tool_result_clearing",
                        beforeHistory, afterHistory, false, -1, null, null, null,
                        elapsedMillis(startNanos), attempts, null);
            } else if (report != null) {
                report = report.withRecoveryAttempts(attempts);
            }
            String triggerName = truncated ? "truncated_response" : "overflow";
            try {
                host.commitRecovery(report, CompactionReason.OVERFLOW, triggerName,
                        beforeContext, afterContext, attempts, snapshot.size());
            } catch (IOException persistenceFailure) {
                restore(host, snapshot);
                long duration = elapsedMillis(startNanos);
                LangfuseTelemetry.recordCompaction(CompactionReason.OVERFLOW,
                        report == null ? "none" : report.strategy(),
                        beforeContext, beforeContext, false, duration, false);
                LangfuseTelemetry.recordOverflowRecovery(attempts, false);
                return ContextRecoveryDecision.failed(new IOException(
                        "上下文溢出恢复失败：保存会话检查点失败（"
                                + safeMessage(persistenceFailure) + "）", persistenceFailure));
            }
            long duration = report == null ? elapsedMillis(startNanos) : report.durationMs();
            LangfuseTelemetry.recordCompaction(CompactionReason.OVERFLOW,
                    report == null ? "full_summary" : report.strategy(),
                    beforeContext, afterContext,
                    report != null && report.splitTurn(), duration, true);
            recoveryPending = true;
            host.prepareRetry();
            return ContextRecoveryDecision.retry();
        }

        // 摘要失败且清理没有带来足够空间：恢复原始上下文，保证有效历史不被破坏。
        restore(host, snapshot);
        long duration = elapsedMillis(startNanos);
        LangfuseTelemetry.recordCompaction(CompactionReason.OVERFLOW,
                report == null ? "none" : report.strategy(),
                beforeContext, beforeContext, false, duration, false);
        LangfuseTelemetry.recordOverflowRecovery(attempts, false);
        String detail = failureDetail(report);
        return ContextRecoveryDecision.failed(new IOException(
                "上下文溢出恢复失败：" + (truncated ? "模型输出被截断且" : "") + detail, failure));
    }

    private static String failureDetail(CompactionReport report) {
        if (report != null && report.failureReason() != null && !report.failureReason().isBlank()) {
            return report.failureReason();
        }
        return "无法生成有效摘要";
    }

    private static void restore(RecoveryHost host, List<LlmClient.Message> snapshot) {
        List<LlmClient.Message> history = host.history();
        history.clear();
        history.addAll(snapshot);
        host.invalidateUsage();
    }

    private static String safeMessage(Throwable failure) {
        String message = failure == null ? null : failure.getMessage();
        return message == null || message.isBlank() ? "未知错误" : message;
    }

    private static long elapsedMillis(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }
}
