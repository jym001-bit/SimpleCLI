package com.simplecli.agent;

import com.simplecli.core.AgentBudget;
import com.simplecli.llm.LlmClient;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentBudgetTest {
    @Test
    void hugeUsageCannotWrapAroundAndDisableTokenLimit() {
        AgentBudget budget = new AgentBudget(Integer.MAX_VALUE, 5, AgentBudget.UNLIMITED_ITERATIONS);
        budget.recordTokens(Integer.MAX_VALUE - 10, 20, Integer.MAX_VALUE);
        budget.recordTokens(100, 0, 100);
        assertEquals(AgentBudget.ExitReason.TOKEN_BUDGET_EXCEEDED, budget.check());
        assertEquals(Integer.MAX_VALUE, budget.totalInputTokens());
        assertEquals(Integer.MAX_VALUE, budget.totalCachedInputTokens());
    }


    @Test
    void initiallyWithinBudget() {
        AgentBudget budget = new AgentBudget(1000, 3, 50);
        assertEquals(AgentBudget.ExitReason.WITHIN_BUDGET, budget.check());
    }

    @Test
    void tokenBudgetExceededAfterAccumulation() {
        AgentBudget budget = new AgentBudget(100, 3, 50);
        budget.recordTokens(60, 30);
        assertEquals(AgentBudget.ExitReason.WITHIN_BUDGET, budget.check());

        budget.recordTokens(20, 0);
        assertEquals(AgentBudget.ExitReason.TOKEN_BUDGET_EXCEEDED, budget.check());
    }

    @Test
    void stagnationDetectedAfterRepeatedToolCalls() {
        AgentBudget budget = new AgentBudget(1_000_000, 3, 50);
        List<LlmClient.ToolCall> sameCall = List.of(
                new LlmClient.ToolCall("call_1",
                        new LlmClient.ToolCall.Function("read_file", "{\"path\":\"a.txt\"}"))
        );

        budget.recordToolCalls(sameCall);
        budget.recordToolCalls(sameCall);
        assertEquals(AgentBudget.ExitReason.WITHIN_BUDGET, budget.check());

        budget.recordToolCalls(sameCall);
        assertEquals(AgentBudget.ExitReason.STAGNATION_DETECTED, budget.check());
    }

    @Test
    void stagnationResetsWhenToolCallsDiffer() {
        AgentBudget budget = new AgentBudget(1_000_000, 3, 50);
        budget.recordToolCalls(List.of(toolCall("read_file", "{\"path\":\"a.txt\"}")));
        budget.recordToolCalls(List.of(toolCall("read_file", "{\"path\":\"a.txt\"}")));
        budget.recordToolCalls(List.of(toolCall("read_file", "{\"path\":\"b.txt\"}")));
        assertEquals(AgentBudget.ExitReason.WITHIN_BUDGET, budget.check());
    }

    /**
     * P2 回归：同一动作交替交换 JSON 键的顺序时，停滞检测必须和重复提醒（RunawayGuard）
     * 用同一套参数表示——按键排序的稳定序列化。修复前 signatureOf 直接拼接原文，
     * 键序一换就是另一个签名，交替到 12 轮也不会触发停滞。
     */
    @Test
    void keyOrderAlternationStillCountsAsStagnation() {
        AgentBudget budget = new AgentBudget(1_000_000, 3, 50);
        LlmClient.ToolCall ab = toolCall("read_file", "{\"path\":\"a.txt\",\"offset\":1}");
        LlmClient.ToolCall ba = toolCall("read_file", "{\"offset\":1,\"path\":\"a.txt\"}");
        budget.recordToolCalls(List.of(ab));
        budget.recordToolCalls(List.of(ba));
        assertEquals(AgentBudget.ExitReason.WITHIN_BUDGET, budget.check());
        budget.recordToolCalls(List.of(ab));
        assertEquals(AgentBudget.ExitReason.STAGNATION_DETECTED, budget.check(),
                "交替交换键顺序的同一动作必须计入停滞：与 RunawayGuard 的动作表示一致");
    }

    /** 守卫：参数值不同（如合法翻页 offset 变化）是进展，不得计入停滞。 */
    @Test
    void distinctParameterValuesAreProgressNotStagnation() {
        AgentBudget budget = new AgentBudget(1_000_000, 3, 50);
        budget.recordToolCalls(List.of(toolCall("grep_code", "{\"pattern\":\"x\",\"offset\":1}")));
        budget.recordToolCalls(List.of(toolCall("grep_code", "{\"pattern\":\"x\",\"offset\":2}")));
        budget.recordToolCalls(List.of(toolCall("grep_code", "{\"pattern\":\"x\",\"offset\":3}")));
        assertEquals(AgentBudget.ExitReason.WITHIN_BUDGET, budget.check(),
                "翻页等参数值变化是正常进展，不能误判停滞");
    }

    /**
     * 守卫：同一批多个调用的先后顺序保留，批内换序算不同动作；
     * A/B 交替的周期识别按计划书先只记录，不强制停止。
     */
    @Test
    void batchCallOrderStillDistinguishesRounds() {
        AgentBudget budget = new AgentBudget(1_000_000, 3, 50);
        LlmClient.ToolCall readA = toolCall("read_file", "{\"path\":\"a.txt\"}");
        LlmClient.ToolCall readB = toolCall("read_file", "{\"path\":\"b.txt\"}");
        budget.recordToolCalls(List.of(readA, readB));
        budget.recordToolCalls(List.of(readB, readA));
        budget.recordToolCalls(List.of(readA, readB));
        assertEquals(AgentBudget.ExitReason.WITHIN_BUDGET, budget.check(),
                "批内调用顺序不同是不同动作，交替 A/B 不触发停滞停止");
    }

    @Test
    void hardIterationLimitTriggersAfterEnoughIterations() {
        AgentBudget budget = new AgentBudget(1_000_000, 3, 3);
        budget.beginIteration();
        budget.beginIteration();
        assertEquals(AgentBudget.ExitReason.WITHIN_BUDGET, budget.check());

        budget.beginIteration();
        assertEquals(AgentBudget.ExitReason.HARD_ITERATION_LIMIT, budget.check());
    }

    @Test
    void stagnationTakesPrecedenceOverTokenBudget() {
        AgentBudget budget = new AgentBudget(100, 2, 50);
        budget.recordTokens(200, 0);
        budget.recordToolCalls(List.of(toolCall("x", "{}")));
        budget.recordToolCalls(List.of(toolCall("x", "{}")));
        assertEquals(AgentBudget.ExitReason.STAGNATION_DETECTED, budget.check());
    }

    @Test
    void invalidConstructorArgumentsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new AgentBudget(0, 3, 50));
        assertThrows(IllegalArgumentException.class, () -> new AgentBudget(100, 1, 50));
        assertThrows(IllegalArgumentException.class, () -> new AgentBudget(100, 3, 0));
    }

    @Test
    void describeExitContainsRelevantNumbers() {
        AgentBudget budget = new AgentBudget(100, 3, 50);
        budget.recordTokens(80, 40);
        String message = budget.describeExit(AgentBudget.ExitReason.TOKEN_BUDGET_EXCEEDED);
        assertTrue(message.contains("120"));
        assertTrue(message.contains("100"));
    }

    @Test
    void defaultTokenBudgetIsUnlimited() {
        // 默认不再用 80% × window 当硬限——长上下文 + 套餐用户场景下太容易撞墙。
        // 默认死循环防护交给 stagnation；硬轮数只在用户显式配置时启用。
        AgentBudget budget = AgentBudget.fromSystemProperties();

        assertEquals(Integer.MAX_VALUE, budget.tokenBudget());
    }

    @Test
    void defaultStagnationWindowLeavesRoomForRunawayReminder() {
        String old = System.getProperty("simplecli.react.stagnation.window");
        try {
            System.clearProperty("simplecli.react.stagnation.window");
            AgentBudget budget = AgentBudget.fromSystemProperties();

            // 重复先达到提醒阈值、被提醒之后仍原样重复，才轮到停滞兜底
            assertTrue(budget.stagnationWindow() > RunawayGuard.DEFAULT_REMIND_AFTER);
        } finally {
            if (old == null) {
                System.clearProperty("simplecli.react.stagnation.window");
            } else {
                System.setProperty("simplecli.react.stagnation.window", old);
            }
        }
    }

    @Test
    void defaultIterationLimitIsUnlimited() {
        String old = System.getProperty("simplecli.react.hard.max.iterations");
        try {
            System.clearProperty("simplecli.react.hard.max.iterations");
            AgentBudget budget = AgentBudget.fromSystemProperties();

            assertEquals(AgentBudget.UNLIMITED_ITERATIONS, budget.hardMaxIterations());
            assertTrue(!budget.hasHardIterationLimit());
            for (int i = 0; i < 100; i++) {
                budget.beginIteration();
            }
            assertEquals(AgentBudget.ExitReason.WITHIN_BUDGET, budget.check());
        } finally {
            if (old == null) {
                System.clearProperty("simplecli.react.hard.max.iterations");
            } else {
                System.setProperty("simplecli.react.hard.max.iterations", old);
            }
        }
    }

    @Test
    void systemPropertyCanEnableHardIterationLimit() {
        String old = System.getProperty("simplecli.react.hard.max.iterations");
        try {
            System.setProperty("simplecli.react.hard.max.iterations", "2");
            AgentBudget budget = AgentBudget.fromSystemProperties();

            assertTrue(budget.hasHardIterationLimit());
            budget.beginIteration();
            budget.beginIteration();
            assertEquals(AgentBudget.ExitReason.HARD_ITERATION_LIMIT, budget.check());
        } finally {
            if (old == null) {
                System.clearProperty("simplecli.react.hard.max.iterations");
            } else {
                System.setProperty("simplecli.react.hard.max.iterations", old);
            }
        }
    }

    @Test
    void systemPropertyCanStillOverrideDynamicTokenBudget() {
        String old = System.getProperty("simplecli.react.token.budget");
        try {
            System.setProperty("simplecli.react.token.budget", "12345");
            AgentBudget budget = AgentBudget.fromSystemProperties();

            assertEquals(12345, budget.tokenBudget());
        } finally {
            if (old == null) {
                System.clearProperty("simplecli.react.token.budget");
            } else {
                System.setProperty("simplecli.react.token.budget", old);
            }
        }
    }

    private LlmClient.ToolCall toolCall(String name, String args) {
        return new LlmClient.ToolCall("call_" + name + "_" + args.hashCode(),
                new LlmClient.ToolCall.Function(name, args));
    }
}
