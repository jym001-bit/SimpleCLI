package com.simplecli.llm;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.SocketTimeoutException;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ContextOverflowClassifierTest {

    @Test
    void recognizesStructuredOverflowCodesOnBadRequest() {
        assertTrue(ContextOverflowClassifier.isContextOverflow(new LlmHttpException(
                400, null,
                "API请求失败: 400 - {\"error\":{\"code\":\"context_length_exceeded\",\"message\":\"too long\"}}")));
        assertTrue(ContextOverflowClassifier.isContextOverflow(new LlmHttpException(
                413, null, "{\"type\":\"prompt_too_long\"}")));
        assertTrue(ContextOverflowClassifier.isContextOverflow(new LlmHttpException(
                422, null, "{\"error_code\":\"context_window_exceeded\"}")));
        assertTrue(ContextOverflowClassifier.isContextOverflow(new LlmStreamingApiException(
                "API请求失败: {\"error\":{\"code\":\"context_length_exceeded\"}}", false)));
    }

    @Test
    void recognizesRestrictedProviderMessages() {
        assertTrue(ContextOverflowClassifier.isContextOverflow(new LlmHttpException(
                400, null, "This model's maximum context length is 128000 tokens")));
        assertTrue(ContextOverflowClassifier.isContextOverflow(new LlmHttpException(
                400, null, "prompt is too long: 210000 tokens > 200000 maximum")));
        assertTrue(ContextOverflowClassifier.isContextOverflow(new LlmHttpException(
                400, null, "请缩短输入：上下文长度超过模型上限")));
        assertTrue(ContextOverflowClassifier.isContextOverflow(
                new IOException("API请求失败: 上下文窗口超出限制")));
    }

    @Test
    void neverTreatsAuthRateLimitNetworkOrGenericErrorsAsOverflow() {
        assertFalse(ContextOverflowClassifier.isContextOverflow(new LlmHttpException(
                401, null, "context_length_exceeded")));
        assertFalse(ContextOverflowClassifier.isContextOverflow(new LlmHttpException(
                403, null, "maximum context length exceeded")));
        assertFalse(ContextOverflowClassifier.isContextOverflow(new LlmHttpException(
                429, null, "rate limit exceeded")));
        assertFalse(ContextOverflowClassifier.isContextOverflow(new LlmHttpException(
                500, null, "context length exceeded")));
        assertFalse(ContextOverflowClassifier.isContextOverflow(new LlmHttpException(
                400, null, "API请求失败: 400 - invalid parameter: temperature")));
        assertFalse(ContextOverflowClassifier.isContextOverflow(new LlmHttpException(
                400, null, "quota exceeded: context_length_exceeded")));
        assertFalse(ContextOverflowClassifier.isContextOverflow(
                new SocketTimeoutException("context length exceeded timeout")));
        assertFalse(ContextOverflowClassifier.isContextOverflow(
                new IOException("connection reset")));
        assertFalse(ContextOverflowClassifier.isContextOverflow(
                new LlmStreamInterruptedException("stream interrupted")));
        assertFalse(ContextOverflowClassifier.isContextOverflow(null));
    }

    @Test
    void checksTruncatedResponseViaFinishReason() {
        assertTrue(ContextOverflowClassifier.isTruncated(new LlmClient.ChatResponse(
                "assistant", "partial", null, null, 10, 20, 0, null, true, "length")));
        assertTrue(ContextOverflowClassifier.isTruncated(new LlmClient.ChatResponse(
                "assistant", "partial", null, null, 10, 20, 0, null, true, "max_tokens")));
        assertFalse(ContextOverflowClassifier.isTruncated(new LlmClient.ChatResponse(
                "assistant", "done", null, null, 10, 20, 0, null, true, "stop")));
        assertFalse(ContextOverflowClassifier.isTruncated(new LlmClient.ChatResponse(
                "assistant", "done", null, null, 10, 20)));
    }
}
