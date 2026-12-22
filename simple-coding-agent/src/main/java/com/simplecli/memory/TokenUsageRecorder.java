package com.simplecli.memory;

import com.simplecli.llm.LlmClient;

/**
 * 压缩摘要等辅助模型调用的用量记录回调。
 *
 * <p>摘要调用不走 {@code AgentExecutionKernel} 的主模型请求路径，因此需要由调用方把
 * 这一次响应的 input/output/cached token 计入当前任务的预算。按调用传入而不是挂在
 * 压缩器字段上，Plan 并行任务和 Team worker 各自持有不同预算时不会串账。</p>
 */
@FunctionalInterface
public interface TokenUsageRecorder {
    TokenUsageRecorder NONE = (inputTokens, outputTokens, cachedInputTokens) -> {
    };

    void record(int inputTokens, int outputTokens, int cachedInputTokens);

    /** 记录一次模型响应的用量；空响应或全零用量直接忽略。 */
    default void record(LlmClient.ChatResponse response) {
        if (response == null) {
            return;
        }
        int input = Math.max(0, response.inputTokens());
        int output = Math.max(0, response.outputTokens());
        int cached = Math.max(0, response.cachedInputTokens());
        if (input == 0 && output == 0 && cached == 0) {
            return;
        }
        record(input, output, cached);
    }
}
