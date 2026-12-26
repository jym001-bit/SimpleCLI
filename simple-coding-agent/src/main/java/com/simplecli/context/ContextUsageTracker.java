package com.simplecli.context;

import com.simplecli.llm.LlmClient;

import java.util.List;
import java.util.function.ToLongFunction;

/**
 * 记录最近一次可靠的供应商 token 用量，用来估算“下一轮请求会占用多少上下文”。
 *
 * <p>供应商返回的 {@code prompt_tokens + completion_tokens} 已经包含当时的 system prompt、
 * 工具定义和历史消息；之后新增的尾部消息（新的用户输入、工具结果、助手回复）再用本地估算补上。
 * 这样比单纯按字符估算更接近真实窗口占用，同时避免把已经压缩前的旧用量继续当作当前占用。</p>
 *
 * <p>以下情况必须调用 {@link #invalidate()}：上下文被压缩/清理/恢复、模型切换、历史被原地改写。
 * 即使忘记调用，锚点消息对象不在当前列表里时也会自动退回本地估算。</p>
 */
public final class ContextUsageTracker {
    private LlmClient.Message anchor;
    private int anchorTokens;
    private String modelKey;

    /**
     * 记录一次成功响应的用量。只有供应商明确给出 usage 且总量大于 0 才采信；
     * 响应本身对应的助手消息应已经追加到 {@code history} 末尾。
     */
    public synchronized void record(List<LlmClient.Message> history, LlmClient.ChatResponse response,
                                    String modelKey) {
        if (response == null || !response.usagePresent() || history == null || history.isEmpty()) {
            return;
        }
        int total = Math.max(0, response.inputTokens()) + Math.max(0, response.outputTokens());
        if (total <= 0) {
            return;
        }
        if (this.modelKey != null && modelKey != null && !this.modelKey.equals(modelKey)) {
            reset();
        }
        this.anchor = history.get(history.size() - 1);
        this.anchorTokens = total;
        this.modelKey = modelKey;
    }

    /**
     * 估算当前上下文占用。
     *
     * @param history           实际发给模型的完整消息列表（含 system）
     * @param toolsSchemaTokens 工具定义估算；仅在退回本地估算时计入（供应商用量已包含它）
     * @param fallbackEstimator 本地消息 token 估算函数
     */
    public synchronized long estimate(List<LlmClient.Message> history, int toolsSchemaTokens,
                                      ToLongFunction<List<LlmClient.Message>> fallbackEstimator) {
        if (history == null || history.isEmpty()) {
            reset();
            return 0L;
        }
        if (anchor != null) {
            int index = identityIndex(history, anchor);
            if (index >= 0) {
                long trailing = index + 1 < history.size()
                        ? fallbackEstimator.applyAsLong(history.subList(index + 1, history.size()))
                        : 0L;
                return anchorTokens + trailing;
            }
            // 锚点消息已经不在当前历史里（压缩/恢复/清理），旧用量作废。
            reset();
        }
        return fallbackEstimator.applyAsLong(history) + Math.max(0, toolsSchemaTokens);
    }

    public synchronized boolean hasProviderUsage() {
        return anchor != null;
    }

    public synchronized String modelKey() {
        return modelKey;
    }

    /** 丢弃旧用量，下一次估算回到本地估算，直到新的可靠响应到来。 */
    public synchronized void invalidate() {
        reset();
    }

    private void reset() {
        anchor = null;
        anchorTokens = 0;
        modelKey = null;
    }

    private static int identityIndex(List<LlmClient.Message> history, LlmClient.Message target) {
        for (int i = history.size() - 1; i >= 0; i--) {
            if (history.get(i) == target) {
                return i;
            }
        }
        return -1;
    }
}
