package com.simplecli.observability;

import com.simplecli.llm.LlmClient;
import com.simplecli.llm.LlmTelemetry;

import java.io.IOException;

/** 把模型层的生成调用接到应用现有的 Langfuse 追踪。 */
public final class LangfuseGenerationObserver implements LlmTelemetry.GenerationObserver {
    @Override
    public LlmClient.ChatResponse observe(String provider, String model, LlmTelemetry.ChatCall action)
            throws IOException {
        return LangfuseTelemetry.observeGeneration(provider, model, action::call);
    }
}
