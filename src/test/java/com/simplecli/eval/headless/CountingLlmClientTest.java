package com.simplecli.eval.headless;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class CountingLlmClientTest {
    @Test void reachingLimitIsNotExhaustionUntilNextRequestIsPrevented() throws Exception {
        var counter = new CountingLlmClient(new StubLlmClient("ok", 0, false, false), 2);
        counter.chat(List.of(), List.of());
        counter.chat(List.of(), List.of());
        assertFalse(counter.budgetExceeded(), "最后一次允许的请求正常完成时不能误报停止");
        assertThrows(BudgetExceededException.class, () -> counter.chat(List.of(), List.of()));
        assertTrue(counter.budgetExceeded());
        assertEquals(2, counter.requests(), "被挡住的请求没有发送给底层client");
    }
}
