package com.simplecli.memory;

import com.simplecli.context.CompactionReason;

/**
 * 一次完整摘要压缩的结果报告，供会话记录、可观测指标和恢复控制使用。
 *
 * <p>{@code tokensBefore/tokensAfter} 是消息列表本身的 token 估算；包含工具定义和 system
 * 的完整上下文占用由 Agent 在调用前后另行计算。{@code historySummary} 与
 * {@code turnPrefixSummary} 只用于本地会话记录，不进入 Langfuse 等外部遥测。</p>
 */
public record CompactionReport(
        boolean compacted,
        CompactionReason reason,
        String strategy,
        int tokensBefore,
        int tokensAfter,
        boolean splitTurn,
        int firstKeptIndex,
        String firstKeptMessageId,
        String historySummary,
        String turnPrefixSummary,
        long durationMs,
        int recoveryAttempts,
        String failureReason
) {
    public static CompactionReport notCompacted(CompactionReason reason, String strategy,
                                                int tokensBefore, int tokensAfter) {
        return new CompactionReport(false, reason, strategy, tokensBefore, tokensAfter,
                false, -1, null, null, null, 0L, 0, null);
    }

    public static CompactionReport failed(CompactionReason reason, String strategy,
                                          int tokensBefore, int tokensAfter, long durationMs,
                                          String failureReason) {
        return new CompactionReport(false, reason, strategy, tokensBefore, tokensAfter,
                false, -1, null, null, null, Math.max(0L, durationMs), 0, failureReason);
    }

    /** 兼容旧压缩器/测试替身：只拿到是否压缩成功时生成最小报告。 */
    public static CompactionReport legacy(boolean compacted, CompactionReason reason,
                                          int tokensBefore, int tokensAfter, long durationMs) {
        return new CompactionReport(compacted, reason, "full_summary",
                tokensBefore, tokensAfter, false, -1, null, null, null,
                Math.max(0L, durationMs), 0, null);
    }

    public CompactionReport withRecoveryAttempts(int attempts) {
        return new CompactionReport(compacted, reason, strategy, tokensBefore, tokensAfter,
                splitTurn, firstKeptIndex, firstKeptMessageId, historySummary, turnPrefixSummary,
                durationMs, Math.max(0, attempts), failureReason);
    }
}
