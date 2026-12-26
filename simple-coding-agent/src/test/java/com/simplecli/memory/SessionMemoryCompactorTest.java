package com.simplecli.memory;

import com.simplecli.llm.LlmClient;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class SessionMemoryCompactorTest {

    @Test
    void disabledPathNeverPrecomputesOrCompacts() {
        StubSessionMemoryCompactor compactor = new StubSessionMemoryCompactor(false, "SUMMARY");
        List<LlmClient.Message> history = historyWithRounds(5, 200);

        assertFalse(compactor.prepareIfNeeded(history, 2_000));
        assertFalse(compactor.compactIfReady(history, 1));
        assertEquals(0, compactor.summaryCalls.get());
    }

    @Test
    void precomputesBeforeThresholdAndAppliesReadySummaryAtThreshold() {
        StubSessionMemoryCompactor compactor = new StubSessionMemoryCompactor(true, "SESSION SUMMARY");
        List<LlmClient.Message> history = historyWithRounds(6, 400);
        int current = TokenBudget.estimateMessagesTokens(history);
        int trigger = current + 200;

        assertTrue(compactor.prepareIfNeeded(history, trigger));
        assertEquals(1, compactor.summaryCalls.get());

        history.add(LlmClient.Message.user("new question " + "x".repeat(1_000)));
        history.add(LlmClient.Message.assistant("new answer"));
        assertTrue(TokenBudget.estimateMessagesTokens(history) >= trigger);
        assertTrue(compactor.compactIfReady(history, trigger));

        assertEquals("system", history.get(0).role());
        assertEquals("user", history.get(1).role());
        assertTrue(history.get(1).content().contains("[会话记忆摘要]"));
        assertTrue(history.get(1).content().contains("SESSION SUMMARY"));
        assertTrue(history.stream().anyMatch(message -> message.content() != null
                && message.content().startsWith("new question")));
        assertTrue(TokenBudget.estimateMessagesTokens(history) < trigger);
    }

    @Test
    void retainedTailStartsAtUserBoundaryAndKeepsToolPair() {
        StubSessionMemoryCompactor compactor = new StubSessionMemoryCompactor(true, "SESSION SUMMARY");
        List<LlmClient.Message> history = historyWithRounds(4, 400);
        history.add(LlmClient.Message.user("tool question"));
        history.add(LlmClient.Message.assistant(null, null, List.of(new LlmClient.ToolCall(
                "call-1", new LlmClient.ToolCall.Function("read_file", "{\"path\":\"a.txt\"}")))));
        history.add(LlmClient.Message.tool("call-1", "file content"));
        history.add(LlmClient.Message.assistant("tool done"));
        int current = TokenBudget.estimateMessagesTokens(history);
        int trigger = current + 100;

        assertTrue(compactor.prepareIfNeeded(history, trigger));
        history.add(LlmClient.Message.user("x".repeat(1_000)));
        history.add(LlmClient.Message.assistant("done"));
        assertTrue(compactor.compactIfReady(history, trigger));

        int toolQuestion = indexOfContent(history, "tool question");
        assertTrue(toolQuestion > 0);
        assertNotNull(history.get(toolQuestion + 1).toolCalls());
        assertEquals("tool", history.get(toolQuestion + 2).role());
        assertEquals("call-1", history.get(toolQuestion + 2).toolCallId());
    }

    @Test
    void staleBoundaryMakesFastPathUnavailableWithoutMutatingHistory() {
        StubSessionMemoryCompactor compactor = new StubSessionMemoryCompactor(true, "SESSION SUMMARY");
        List<LlmClient.Message> history = historyWithRounds(6, 300);
        int trigger = TokenBudget.estimateMessagesTokens(history) + 100;
        assertTrue(compactor.prepareIfNeeded(history, trigger));

        List<LlmClient.Message> replacement = history.stream()
                .map(message -> new LlmClient.Message(message.role(), message.content(), message.reasoningContent(),
                        message.toolCalls(), message.toolCallId(), message.contentParts()))
                .toList();
        history.clear();
        history.addAll(replacement);
        int before = history.size();

        assertFalse(compactor.compactIfReady(history, 1));
        assertEquals(before, history.size());
    }

    @Test
    void summarizeIncrementRejectsTruncatedOrToolCallingResponses() {
        LlmClient truncated = new FixedResponseClient("SESSION MEMORY", "length", List.of());
        SessionMemoryCompactor truncatedCompactor = new SessionMemoryCompactor(
                truncated, true, new SessionMemoryCompactor.Config(0.5, 1, 1, 10_000), Runnable::run);
        assertThrows(IOException.class,
                () -> truncatedCompactor.summarizeIncrement(null, List.of(LlmClient.Message.user("q"))));

        LlmClient withTools = new FixedResponseClient("SESSION MEMORY", "stop", List.of(
                new LlmClient.ToolCall("c1", new LlmClient.ToolCall.Function("read_file", "{}"))));
        SessionMemoryCompactor toolCompactor = new SessionMemoryCompactor(
                withTools, true, new SessionMemoryCompactor.Config(0.5, 1, 1, 10_000), Runnable::run);
        assertThrows(IOException.class,
                () -> toolCompactor.summarizeIncrement(null, List.of(LlmClient.Message.user("q"))));
    }

    @Test
    void summarizeIncrementTruncatesLargeToolResults() throws IOException {
        int limit = ConversationHistoryCompactor.MAX_TOOL_RESULT_SUMMARY_CHARS;
        String toolText = "TOOL_HEAD " + "t".repeat(limit + 3_000) + " TOOL_TAIL";
        RecordingPromptClient client = new RecordingPromptClient("SESSION MEMORY");
        SessionMemoryCompactor compactor = new SessionMemoryCompactor(
                client, true, new SessionMemoryCompactor.Config(0.5, 1, 1, 10_000), Runnable::run);

        assertEquals("SESSION MEMORY", compactor.summarizeIncrement(null, List.of(
                LlmClient.Message.tool("call-1", toolText),
                LlmClient.Message.user("user fact"))));

        assertTrue(client.lastPrompt.contains("TOOL_HEAD"));
        assertFalse(client.lastPrompt.contains("TOOL_TAIL"));
        assertTrue(client.lastPrompt.contains("more characters truncated"));
        assertTrue(client.lastPrompt.contains("user fact"));
    }

    private static List<LlmClient.Message> historyWithRounds(int rounds, int charsPerMessage) {
        List<LlmClient.Message> history = new ArrayList<>();
        history.add(LlmClient.Message.system("system"));
        for (int i = 0; i < rounds; i++) {
            history.add(LlmClient.Message.user("Q" + i + " " + "u".repeat(charsPerMessage)));
            history.add(LlmClient.Message.assistant("A" + i + " " + "a".repeat(charsPerMessage)));
        }
        return history;
    }

    private static int indexOfContent(List<LlmClient.Message> history, String content) {
        for (int i = 0; i < history.size(); i++) {
            if (content.equals(history.get(i).content())) return i;
        }
        return -1;
    }

    private static final class FixedResponseClient implements LlmClient {
        private final String content;
        private final String finishReason;
        private final List<ToolCall> toolCalls;

        private FixedResponseClient(String content, String finishReason, List<ToolCall> toolCalls) {
            this.content = content;
            this.finishReason = finishReason;
            this.toolCalls = toolCalls;
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) {
            return new ChatResponse("assistant", content, null, toolCalls,
                    10, 10, 0, null, false, finishReason);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) {
            return chat(messages, tools);
        }

        @Override
        public String getModelName() {
            return "test";
        }

        @Override
        public String getProviderName() {
            return "test";
        }
    }

    private static final class RecordingPromptClient implements LlmClient {
        private final String content;
        private String lastPrompt;

        private RecordingPromptClient(String content) {
            this.content = content;
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) {
            lastPrompt = messages.get(1).content();
            return new ChatResponse("assistant", content, List.of(), 0, 0);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) {
            return chat(messages, tools);
        }

        @Override
        public String getModelName() {
            return "test";
        }

        @Override
        public String getProviderName() {
            return "test";
        }
    }

    private static final class StubSessionMemoryCompactor extends SessionMemoryCompactor {
        private final AtomicInteger summaryCalls = new AtomicInteger();
        private final String summary;

        private StubSessionMemoryCompactor(boolean enabled, String summary) {
            super(null, enabled, new Config(0.50, 1, 1, 10_000), Runnable::run);
            this.summary = summary;
        }

        @Override
        protected String summarizeIncrement(String previousSummary, List<LlmClient.Message> messages)
                throws IOException {
            summaryCalls.incrementAndGet();
            return summary;
        }
    }
}
