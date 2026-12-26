package com.simplecli.memory;

import com.simplecli.llm.LlmClient;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TokenBudgetTest {

    @Test
    void shouldCalculateAvailableTokens() {
        TokenBudget budget = new TokenBudget(128000);
        int available = budget.getAvailableForConversation();
        // 128000 - 500(system) - 800(tools) - 2000(response)
        assertEquals(124700, available);
    }

    @Test
    void shouldTrackUsageStats() {
        TokenBudget budget = new TokenBudget(128000);
        budget.recordUsage(1000, 500);
        budget.recordUsage(1200, 600);

        assertEquals(2200, budget.getTotalInputTokens());
        assertEquals(1100, budget.getTotalOutputTokens());
        assertEquals(2, budget.getLlmCallCount());
    }

    @Test
    void shouldEstimateMessageTokens() {
        List<LlmClient.Message> messages = List.of(
                LlmClient.Message.system("系统提示"),
                LlmClient.Message.user("用户消息")
        );

        int tokens = TokenBudget.estimateMessagesTokens(messages);
        assertTrue(tokens > 0);
        // 至少包含两条消息的开销
        assertTrue(tokens >= 8); // 2 messages * 4 overhead
    }

    @Test
    void shouldCountReasoningContentInMessageEstimate() {
        LlmClient.Message plain = LlmClient.Message.assistant("answer");
        LlmClient.Message thinking = LlmClient.Message.assistant("r".repeat(4_000), "answer");

        int plainTokens = TokenBudget.estimateMessageTokens(plain);
        int thinkingTokens = TokenBudget.estimateMessageTokens(thinking);

        assertEquals(plainTokens + 1_000, thinkingTokens);
    }

    @Test
    void shouldGenerateUsageReport() {
        TokenBudget budget = new TokenBudget(128000);
        budget.recordUsage(1000, 500);

        String report = budget.getUsageReport();
        assertTrue(report.contains("1 次"));
        assertTrue(report.contains("1000"));
    }
}
