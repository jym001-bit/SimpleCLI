package com.simplecli.context;

import com.simplecli.llm.LlmClient;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ContextUsageTrackerTest {

    @Test
    void usesProviderUsagePlusTrailingEstimate() {
        ContextUsageTracker tracker = new ContextUsageTracker();
        List<LlmClient.Message> history = new ArrayList<>();
        history.add(LlmClient.Message.system("system"));
        history.add(LlmClient.Message.user("question"));
        history.add(LlmClient.Message.assistant("answer"));
        tracker.record(history, response(100, 20), "provider/model");

        history.add(LlmClient.Message.user("next"));

        assertEquals(127L, tracker.estimate(history, 50, messages -> 7L));
        assertTrue(tracker.hasProviderUsage());
        assertEquals("provider/model", tracker.modelKey());
    }

    @Test
    void invalidateDropsProviderUsageAndFallsBackToLocalEstimate() {
        ContextUsageTracker tracker = new ContextUsageTracker();
        List<LlmClient.Message> history = new ArrayList<>();
        history.add(LlmClient.Message.system("system"));
        history.add(LlmClient.Message.user("question"));
        history.add(LlmClient.Message.assistant("answer"));
        tracker.record(history, response(100, 20), "provider/model");

        // Agent 替换 system prompt 后会立即调用 invalidate，避免沿用旧前缀的真实用量。
        history.set(0, LlmClient.Message.system("system changed"));
        tracker.invalidate();

        assertEquals(57L, tracker.estimate(history, 50, messages -> 7L));
        assertFalse(tracker.hasProviderUsage());
    }

    @Test
    void modelSwitchResetsAnchor() {
        ContextUsageTracker tracker = new ContextUsageTracker();
        List<LlmClient.Message> history = new ArrayList<>();
        history.add(LlmClient.Message.system("system"));
        history.add(LlmClient.Message.user("question"));
        history.add(LlmClient.Message.assistant("answer"));
        tracker.record(history, response(100, 20), "provider/model-a");

        tracker.record(history, response(200, 30), "provider/model-b");

        assertEquals(230L, tracker.estimate(history, 50, messages -> 7L));
        assertEquals("provider/model-b", tracker.modelKey());
    }

    @Test
    void missingUsageDoesNotRecordAnchor() {
        ContextUsageTracker tracker = new ContextUsageTracker();
        List<LlmClient.Message> history = new ArrayList<>();
        history.add(LlmClient.Message.system("system"));
        history.add(LlmClient.Message.user("question"));
        history.add(LlmClient.Message.assistant("answer"));

        tracker.record(history, new LlmClient.ChatResponse("assistant", "answer",
                null, List.of(), 0, 0, 0, "model", false, "stop"), "provider/model");

        assertFalse(tracker.hasProviderUsage());
        assertEquals(57L, tracker.estimate(history, 50, messages -> 7L));
    }

    @Test
    void removedAnchorMessageResetsToLocalEstimate() {
        ContextUsageTracker tracker = new ContextUsageTracker();
        List<LlmClient.Message> history = new ArrayList<>();
        history.add(LlmClient.Message.system("system"));
        history.add(LlmClient.Message.user("question"));
        LlmClient.Message answer = LlmClient.Message.assistant("answer");
        history.add(answer);
        tracker.record(history, response(100, 20), "provider/model");

        history.remove(answer);

        assertEquals(57L, tracker.estimate(history, 50, messages -> 7L));
        assertFalse(tracker.hasProviderUsage());
    }

    private static LlmClient.ChatResponse response(int input, int output) {
        return new LlmClient.ChatResponse("assistant", "answer", null, List.of(),
                input, output, 0, "model", true, "stop");
    }
}
