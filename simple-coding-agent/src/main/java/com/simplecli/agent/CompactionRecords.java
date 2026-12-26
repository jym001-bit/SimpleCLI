package com.simplecli.agent;

import com.simplecli.context.CompactionReason;
import com.simplecli.memory.CompactionReport;

import java.util.LinkedHashMap;
import java.util.Map;

/** Plan/Team 等模式写压缩事件时共用的元数据构造，字段与 ReAct 保持一致。 */
final class CompactionRecords {
    private CompactionRecords() {
    }

    static Map<String, Object> metadata(CompactionReason reason, String trigger, CompactionReport report,
                                        String strategy, long tokensBefore, long tokensAfter,
                                        int attempts, int beforeMessages, int afterMessages) {
        Map<String, Object> metadata = new LinkedHashMap<>();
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
}
