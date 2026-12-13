package com.paicli.observability;

import com.paicli.llm.LlmClient;
import com.paicli.llm.LlmTelemetry;

import java.io.IOException;

/** 把模型层的生成调用接到应用现有的 Langfuse 追踪。 */
public final class LangfuseGenerationObserver implements LlmTelemetry.GenerationObserver {
    @Override
    public LlmClient.ChatResponse observe(String provider, String model, LlmTelemetry.ChatCall action)
            throws IOException {
        return LangfuseTelemetry.observeGeneration(provider, model, action::call);
    }
}
