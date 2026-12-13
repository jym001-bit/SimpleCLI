package com.simplecli.llm;

import java.io.IOException;
import java.util.ServiceLoader;

/** 模型层只提供生成调用的追踪入口，不依赖应用的追踪实现。 */
public final class LlmTelemetry {
    private LlmTelemetry() {}

    @FunctionalInterface
    public interface ChatCall {
        LlmClient.ChatResponse call() throws IOException;
    }

    @FunctionalInterface
    public interface GenerationObserver {
        LlmClient.ChatResponse observe(String provider, String model, ChatCall action) throws IOException;
    }

    private static final class ObserverHolder {
        // 单独使用 simple-ai 时没有应用实现，直接执行模型调用。
        private static final GenerationObserver OBSERVER = ServiceLoader
                .load(GenerationObserver.class, LlmTelemetry.class.getClassLoader())
                .findFirst().orElse((provider, model, action) -> action.call());
    }

    static LlmClient.ChatResponse observeGeneration(String provider, String model, ChatCall action)
            throws IOException {
        return ObserverHolder.OBSERVER.observe(provider, model, action);
    }
}
