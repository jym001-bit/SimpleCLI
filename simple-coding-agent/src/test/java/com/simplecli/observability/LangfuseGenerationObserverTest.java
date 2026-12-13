package com.simplecli.observability;

import com.simplecli.llm.LlmTelemetry;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ServiceLoader;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LangfuseGenerationObserverTest {
    @Test
    void appSuppliesItsObserverWithoutChangingModelFailures() {
        var observer = ServiceLoader.load(LlmTelemetry.GenerationObserver.class,
                LlmTelemetry.class.getClassLoader()).findFirst().orElseThrow();
        assertInstanceOf(LangfuseGenerationObserver.class, observer);
        IOException failure = new IOException("test model failure");
        assertSame(failure, assertThrows(IOException.class,
                () -> observer.observe("test-provider", "test-model", () -> { throw failure; })));
    }
}
