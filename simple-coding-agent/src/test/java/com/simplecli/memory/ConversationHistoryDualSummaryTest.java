package com.simplecli.memory;

import com.simplecli.ai.runtime.CancellationContext;
import com.simplecli.ai.runtime.CancellationToken;
import com.simplecli.context.CompactionReason;
import com.simplecli.context.CompactionSettings;
import com.simplecli.llm.LlmClient;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Token 模式双摘要压缩：历史摘要 A、split turn 前缀摘要 B、原样保留区 C。
 *
 * <p>所有用例用脚本化的 {@link ScriptedSummaryClient}，不调用真实模型。</p>
 */
class ConversationHistoryDualSummaryTest {

    private static final int TRIGGER = 1_000;

    @Test
    void normalCompactionOnlyGeneratesHistorySummaryAndKeepsRecentMessagesVerbatim() {
        ScriptedSummaryClient client = new ScriptedSummaryClient(prompt -> structuredHistory("NEW_HISTORY"));
        List<int[]> usage = new ArrayList<>();
        ConversationHistoryCompactor compactor = new ConversationHistoryCompactor(
                client, new CompactionSettings(true, true, 16_384, 40));
        LlmClient.Message oldUser1 = LlmClient.Message.user("OLD_USER_ONE " + "a".repeat(3_000));
        LlmClient.Message oldAssistant1 = LlmClient.Message.assistant("OLD_ASSISTANT_ONE " + "b".repeat(3_000));
        LlmClient.Message oldUser2 = LlmClient.Message.user("OLD_USER_TWO " + "c".repeat(3_000));
        LlmClient.Message oldAssistant2 = LlmClient.Message.assistant("OLD_ASSISTANT_TWO " + "d".repeat(3_000));
        LlmClient.Message recentUser = LlmClient.Message.user("RECENT_USER_VERBATIM " + "e".repeat(80));
        LlmClient.Message recentAssistant = LlmClient.Message.assistant("RECENT_ASSISTANT_VERBATIM " + "f".repeat(75));
        List<LlmClient.Message> history = new ArrayList<>(List.of(
                LlmClient.Message.system("SYSTEM"), oldUser1, oldAssistant1, oldUser2, oldAssistant2,
                recentUser, recentAssistant));
        LlmClient.Message firstKept = history.get(5);

        boolean compacted = compactor.compactIfNeeded(history, TRIGGER, usageRecorder(usage));

        assertTrue(compacted);
        assertEquals(1, client.prompts.size(), "普通压缩只应生成一份历史摘要");
        String prompt = client.prompts.get(0);
        assertTrue(prompt.contains("OLD_USER_ONE"), "历史摘要输入应包含区域 A");
        assertTrue(prompt.contains("OLD_ASSISTANT_TWO"));
        assertFalse(prompt.contains("RECENT_USER_VERBATIM"), "近期保留区不应进入摘要输入");
        assertFalse(prompt.contains("## Original Request"));
        assertEquals(5, history.size());
        assertEquals("system", history.get(0).role());
        assertEquals("user", history.get(1).role());
        assertTrue(history.get(1).content().startsWith(CompactionMessages.HISTORY_SUMMARY_PREFIX));
        assertTrue(history.get(1).content().contains("NEW_HISTORY"));
        assertFalse(history.get(1).content().contains(CompactionMessages.TURN_PREFIX_SUMMARY_PREFIX));
        assertEquals(CompactionMessages.SUMMARY_ACK, history.get(2).content());
        assertEquals(recentUser, history.get(3), "近期用户消息必须原样保留");
        assertEquals(recentAssistant, history.get(4), "近期助手消息必须原样保留");
        assertArrayEquals(new int[]{30, 12, 4}, usage.get(0));
        assertEquals(1, usage.size(), "每条摘要响应只记录一次用量");

        CompactionReport report = compactor.takeLastReport();
        assertNotNull(report);
        assertTrue(report.compacted());
        assertEquals(CompactionReason.THRESHOLD, report.reason());
        assertEquals("full_summary", report.strategy());
        assertFalse(report.splitTurn());
        assertNull(report.turnPrefixSummary());
        assertEquals(ConversationHistoryCompactor.firstKeptMessageId(firstKept), report.firstKeptMessageId());
        assertEquals(5, report.firstKeptIndex());
        assertTrue(report.tokensAfter() < report.tokensBefore());
    }

    @Test
    void splitTurnGeneratesHistoryAndCurrentTaskPrefixSummariesSeparately() {
        ScriptedSummaryClient client = new ScriptedSummaryClient(prompt -> {
            if (prompt.contains("本轮前半部分消息")) {
                return structuredTurnPrefix("TURN_PREFIX_BODY");
            }
            return structuredHistory("HISTORY_BODY");
        });
        List<int[]> usage = new ArrayList<>();
        ConversationHistoryCompactor compactor = new ConversationHistoryCompactor(
                client, new CompactionSettings(true, true, 16_384, 120));
        LlmClient.ToolCall readCall = new LlmClient.ToolCall(
                "call-read-1", new LlmClient.ToolCall.Function("read_file", "{\"path\":\"order.java\"}"));
        LlmClient.ToolCall editCall = new LlmClient.ToolCall(
                "call-edit-1", new LlmClient.ToolCall.Function(
                        "edit_file", "{\"path\":\"order.java\",\"old_text\":\"a\",\"new_text\":\"b\"}"));
        LlmClient.Message oldUser = LlmClient.Message.user("OLD_USER_A " + "a".repeat(1_990));
        LlmClient.Message oldAssistant = LlmClient.Message.assistant("OLD_ASSISTANT_A " + "b".repeat(1_990));
        LlmClient.Message currentUser = LlmClient.Message.user("REFACTOR_ORDER_MODULE " + "c".repeat(180));
        LlmClient.Message assistantRead = LlmClient.Message.assistant(
                "PREPARE_READ " + "d".repeat(187), List.of(readCall));
        LlmClient.Message toolReadResult = LlmClient.Message.tool(
                "call-read-1", "TOOL_ONE_OUTCOME " + "e".repeat(185));
        LlmClient.Message assistantEdit = LlmClient.Message.assistant(
                "PREPARE_EDIT " + "f".repeat(187), List.of(editCall));
        LlmClient.Message toolEditResult = LlmClient.Message.tool(
                "call-edit-1", "TOOL_TWO_OUTCOME " + "g".repeat(185));
        LlmClient.Message finalAssistant = LlmClient.Message.assistant("FINAL_ANSWER_C " + "h".repeat(185));
        List<LlmClient.Message> history = new ArrayList<>(List.of(
                LlmClient.Message.system("SYSTEM"), oldUser, oldAssistant, currentUser,
                assistantRead, toolReadResult, assistantEdit, toolEditResult, finalAssistant));
        LlmClient.Message firstKept = history.get(6);

        boolean compacted = compactor.compactIfNeeded(history, TRIGGER, usageRecorder(usage));

        assertTrue(compacted);
        assertEquals(2, client.prompts.size(), "split turn 应生成历史摘要 + 当前任务前缀摘要两次调用");
        String historyPrompt = client.prompts.get(0);
        String prefixPrompt = client.prompts.get(1);
        assertTrue(historyPrompt.contains("OLD_USER_A"));
        assertTrue(historyPrompt.contains("OLD_ASSISTANT_A"));
        assertFalse(historyPrompt.contains("REFACTOR_ORDER_MODULE"), "当前任务区域 B 不应混入历史摘要");
        assertTrue(prefixPrompt.contains("REFACTOR_ORDER_MODULE"), "前缀摘要应包含当前用户请求");
        assertTrue(prefixPrompt.contains("TOOL_ONE_OUTCOME"), "前缀摘要应包含本轮已发生的工具结果");
        assertFalse(prefixPrompt.contains("TOOL_TWO_OUTCOME"), "原样保留区 C 不应进入前缀摘要");
        assertFalse(prefixPrompt.contains("FINAL_ANSWER_C"));

        assertEquals(5, history.size());
        String summaryMessage = history.get(1).content();
        assertTrue(summaryMessage.startsWith(CompactionMessages.HISTORY_SUMMARY_PREFIX));
        assertTrue(summaryMessage.contains("HISTORY_BODY"));
        assertTrue(summaryMessage.contains(CompactionMessages.TURN_PREFIX_SUMMARY_PREFIX));
        assertTrue(summaryMessage.contains("TURN_PREFIX_BODY"));
        assertEquals("assistant", history.get(2).role());
        assertEquals("call-edit-1", history.get(2).toolCalls().get(0).id());
        assertEquals("tool", history.get(3).role());
        assertEquals("call-edit-1", history.get(3).toolCallId());
        assertEquals(finalAssistant, history.get(4), "切点后的工具调用、结果和回答必须原样保留");
        assertEquals(2, usage.size());
        assertArrayEquals(new int[]{30, 12, 4}, usage.get(0));
        assertArrayEquals(new int[]{30, 12, 4}, usage.get(1));

        CompactionReport report = compactor.takeLastReport();
        assertTrue(report.compacted());
        assertEquals("dual_summary", report.strategy());
        assertTrue(report.splitTurn());
        assertTrue(report.historySummary().contains("HISTORY_BODY"));
        assertTrue(report.turnPrefixSummary().contains("TURN_PREFIX_BODY"));
        assertEquals(ConversationHistoryCompactor.firstKeptMessageId(firstKept), report.firstKeptMessageId());
        assertEquals(6, report.firstKeptIndex());
    }

    @Test
    void turnWithoutEarlierHistoryOnlyGeneratesCurrentTaskPrefixSummary() {
        ScriptedSummaryClient client = new ScriptedSummaryClient(prompt -> structuredTurnPrefix("ONLY_PREFIX"));
        List<int[]> usage = new ArrayList<>();
        ConversationHistoryCompactor compactor = new ConversationHistoryCompactor(
                client, new CompactionSettings(true, true, 16_384, 20));
        LlmClient.ToolCall call = new LlmClient.ToolCall(
                "call-only", new LlmClient.ToolCall.Function("read_file", "{}"));
        LlmClient.Message user = LlmClient.Message.user("ONLY_CURRENT_REQUEST " + "a".repeat(1_980));
        LlmClient.Message assistantCall = LlmClient.Message.assistant(
                "CALLING_TOOL " + "b".repeat(1_988), List.of(call));
        LlmClient.Message toolResult = LlmClient.Message.tool("call-only", "TOOL_RESULT_ONLY " + "c".repeat(1_985));
        LlmClient.Message finalAnswer = LlmClient.Message.assistant("FINAL_ONLY " + "d".repeat(1_990));
        List<LlmClient.Message> history = new ArrayList<>(List.of(
                LlmClient.Message.system("SYSTEM"), user, assistantCall, toolResult, finalAnswer));

        boolean compacted = compactor.compactIfNeeded(history, TRIGGER, usageRecorder(usage));

        assertTrue(compacted);
        assertEquals(1, client.prompts.size(), "没有历史任务时不应额外生成历史摘要");
        String prompt = client.prompts.get(0);
        assertTrue(prompt.contains("本轮前半部分消息"));
        assertTrue(prompt.contains("ONLY_CURRENT_REQUEST"));
        assertTrue(prompt.contains("TOOL_RESULT_ONLY"));
        assertFalse(prompt.contains("FINAL_ONLY"));

        assertEquals(3, history.size());
        assertEquals("system", history.get(0).role());
        assertTrue(history.get(1).content().startsWith(CompactionMessages.TURN_PREFIX_SUMMARY_PREFIX));
        assertTrue(history.get(1).content().contains("ONLY_PREFIX"));
        assertFalse(history.get(1).content().contains(CompactionMessages.HISTORY_SUMMARY_PREFIX));
        assertEquals(finalAnswer, history.get(2));

        CompactionReport report = compactor.takeLastReport();
        assertEquals("turn_prefix_summary", report.strategy());
        assertTrue(report.splitTurn());
        assertNull(report.historySummary());
        assertNotNull(report.turnPrefixSummary());
        assertEquals(1, usage.size());
    }

    @Test
    void previousSummaryIsMergedIncrementallyInsteadOfNested() {
        ScriptedSummaryClient client = new ScriptedSummaryClient(prompt -> {
            assertTrue(prompt.contains("已有历史摘要"), "已有摘要时必须走增量合并提示词");
            assertTrue(prompt.contains("OLD_SUMMARY_FACT"));
            assertTrue(prompt.contains("NEW_DELTA_FACT"));
            return structuredHistory("UPDATED_SUMMARY_FACT");
        });
        ConversationHistoryCompactor compactor = new ConversationHistoryCompactor(
                client, new CompactionSettings(true, true, 16_384, 40));
        LlmClient.Message previousSummary = LlmClient.Message.user(
                CompactionMessages.HISTORY_SUMMARY_PREFIX + "\n" + structuredHistory("OLD_SUMMARY_FACT"));
        LlmClient.Message ack = LlmClient.Message.assistant(CompactionMessages.SUMMARY_ACK);
        LlmClient.Message deltaUser = LlmClient.Message.user("NEW_DELTA_FACT " + "a".repeat(1_990));
        LlmClient.Message deltaAssistant = LlmClient.Message.assistant("DELTA_ANSWER " + "b".repeat(1_990));
        LlmClient.Message tailUser = LlmClient.Message.user("TAIL_QUESTION " + "c".repeat(80));
        LlmClient.Message tailAssistant = LlmClient.Message.assistant("TAIL_ANSWER " + "d".repeat(80));
        List<LlmClient.Message> history = new ArrayList<>(List.of(
                LlmClient.Message.system("SYSTEM"), previousSummary, ack,
                deltaUser, deltaAssistant, tailUser, tailAssistant));

        assertTrue(compactor.compactIfNeeded(history, TRIGGER));

        assertEquals(1, client.prompts.size());
        assertEquals(5, history.size());
        String summaryMessage = history.get(1).content();
        assertTrue(summaryMessage.startsWith(CompactionMessages.HISTORY_SUMMARY_PREFIX));
        assertTrue(summaryMessage.contains("UPDATED_SUMMARY_FACT"));
        assertFalse(summaryMessage.contains("OLD_SUMMARY_FACT"), "旧摘要正文不应被嵌套保留");
        assertEquals(1, occurrences(summaryMessage, CompactionMessages.HISTORY_SUMMARY_PREFIX),
                "压缩后只应存在一条摘要消息");
        assertEquals(tailUser, history.get(3));
        assertEquals(tailAssistant, history.get(4));
        CompactionReport report = compactor.takeLastReport();
        assertEquals("full_summary", report.strategy());
        assertTrue(report.historySummary().contains("UPDATED_SUMMARY_FACT"));
    }

    @Test
    void summaryFailureRestoresOriginalHistory() throws IOException {
        ScriptedSummaryClient client = new ScriptedSummaryClient(prompt -> {
            throw new IOException("maximum context length exceeded in summary call");
        });
        ConversationHistoryCompactor compactor = new ConversationHistoryCompactor(
                client, new CompactionSettings(true, true, 16_384, 40));
        List<LlmClient.Message> history = twoOldTurnsPlusTail();
        List<LlmClient.Message> before = List.copyOf(history);

        boolean compacted = compactor.compactIfNeeded(history, TRIGGER);

        assertFalse(compacted);
        assertEquals(before, history, "摘要调用失败必须保持原有效上下文不变");
        CompactionReport report = compactor.takeLastReport();
        assertFalse(report.compacted());
        assertTrue(report.failureReason().contains("history summary failed"), report.failureReason());
    }

    @Test
    void emptySummaryResponseRestoresOriginalHistory() {
        ScriptedSummaryClient client = new ScriptedSummaryClient(prompt -> "   ");
        ConversationHistoryCompactor compactor = new ConversationHistoryCompactor(
                client, new CompactionSettings(true, true, 16_384, 40));
        List<LlmClient.Message> history = twoOldTurnsPlusTail();
        List<LlmClient.Message> before = List.copyOf(history);

        boolean compacted = compactor.compactIfNeeded(history, TRIGGER);

        assertFalse(compacted);
        assertEquals(before, history);
        assertTrue(compactor.takeLastReport().failureReason().contains("empty"));
    }

    @Test
    void summaryThatDoesNotReduceTokensIsRejectedAndHistoryIsUnchanged() {
        String huge = structuredHistory("HUGE_" + "z".repeat(5_000));
        ScriptedSummaryClient client = new ScriptedSummaryClient(prompt -> huge);
        ConversationHistoryCompactor compactor = new ConversationHistoryCompactor(
                client, new CompactionSettings(true, true, 16_384, 80));
        LlmClient.Message oldUser = LlmClient.Message.user("OLD_USER " + "a".repeat(1_990));
        LlmClient.Message oldAssistant = LlmClient.Message.assistant("OLD_ASSISTANT " + "b".repeat(1_990));
        LlmClient.Message tailUser = LlmClient.Message.user("TAIL_USER " + "c".repeat(180));
        LlmClient.Message tailAssistant = LlmClient.Message.assistant("TAIL_ASSISTANT " + "d".repeat(180));
        List<LlmClient.Message> history = new ArrayList<>(List.of(
                LlmClient.Message.system("SYSTEM"), oldUser, oldAssistant, tailUser, tailAssistant));
        List<LlmClient.Message> before = List.copyOf(history);

        boolean compacted = compactor.compactIfNeeded(history, TRIGGER);

        assertFalse(compacted, "摘要没有降低 token 时不能提交压缩结果");
        assertEquals(before, history);
        CompactionReport report = compactor.takeLastReport();
        assertFalse(report.compacted());
        assertTrue(report.failureReason().contains("did not reduce token usage"), report.failureReason());
    }

    @Test
    void cancellationDuringSummaryCallLeavesHistoryUnchanged() {
        CancellationToken token = CancellationContext.startRun();
        try (var ignored = CancellationContext.bind(token)) {
            ScriptedSummaryClient client = new ScriptedSummaryClient(prompt -> {
                token.cancel();
                return structuredHistory("SHOULD_NOT_COMMIT");
            });
            ConversationHistoryCompactor compactor = new ConversationHistoryCompactor(
                    client, new CompactionSettings(true, true, 16_384, 40));
            List<LlmClient.Message> history = twoOldTurnsPlusTail();
            List<LlmClient.Message> before = List.copyOf(history);

            boolean compacted = compactor.compactIfNeeded(history, TRIGGER);

            assertFalse(compacted);
            assertEquals(before, history);
            assertTrue(compactor.takeLastReport().failureReason().contains("cancelled"));
        } finally {
            CancellationContext.clear(token);
        }
    }

    @Test
    void repeatedCompactionsReuseOneSummaryWithoutDuplicateInjection() {
        List<String> calls = new ArrayList<>();
        ScriptedSummaryClient client = new ScriptedSummaryClient(prompt -> {
            calls.add(prompt);
            return structuredHistory("SUMMARY_ROUND_" + calls.size());
        });
        List<int[]> usage = new ArrayList<>();
        ConversationHistoryCompactor compactor = new ConversationHistoryCompactor(
                client, new CompactionSettings(true, true, 16_384, 40));
        List<LlmClient.Message> history = new ArrayList<>(List.of(
                LlmClient.Message.system("SYSTEM"),
                LlmClient.Message.user("ROUND_ONE_OLD_USER " + "a".repeat(2_000)),
                LlmClient.Message.assistant("ROUND_ONE_OLD_ASSISTANT " + "b".repeat(2_000)),
                LlmClient.Message.user("ROUND_ONE_TAIL_USER " + "c".repeat(80)),
                LlmClient.Message.assistant("ROUND_ONE_TAIL_ASSISTANT " + "d".repeat(80))));

        assertTrue(compactor.compactIfNeeded(history, TRIGGER, usageRecorder(usage)));
        assertEquals(1, occurrenceOfSummaryMessages(history));
        String firstSummary = history.get(1).content();
        assertTrue(firstSummary.contains("SUMMARY_ROUND_1"));

        history.add(LlmClient.Message.user("ROUND_TWO_OLD_USER " + "e".repeat(2_000)));
        history.add(LlmClient.Message.assistant("ROUND_TWO_OLD_ASSISTANT " + "f".repeat(2_000)));
        history.add(LlmClient.Message.user("ROUND_TWO_TAIL_USER " + "g".repeat(80)));
        history.add(LlmClient.Message.assistant("ROUND_TWO_TAIL_ASSISTANT " + "h".repeat(80)));

        assertTrue(compactor.compactIfNeeded(history, TRIGGER, usageRecorder(usage)));

        assertEquals(2, calls.size());
        assertTrue(calls.get(1).contains("已有历史摘要"), "第二次压缩必须走增量合并");
        assertTrue(calls.get(1).contains("SUMMARY_ROUND_1"), "增量合并应看到上一份摘要");
        assertTrue(calls.get(1).contains("ROUND_TWO_OLD_USER"), "增量合并应包含上一摘要之后的新历史");
        assertFalse(calls.get(1).contains("ROUND_TWO_TAIL_USER"), "尾部保留区不应进入摘要输入");
        assertEquals(1, occurrenceOfSummaryMessages(history), "多次压缩后只能保留一条摘要消息");
        assertTrue(history.get(1).content().contains("SUMMARY_ROUND_2"));
        assertEquals(1, occurrences(history.get(1).content(), CompactionMessages.HISTORY_SUMMARY_PREFIX));
        assertEquals("ROUND_TWO_TAIL_USER " + "g".repeat(80), history.get(3).content());
        assertEquals("ROUND_TWO_TAIL_ASSISTANT " + "h".repeat(80), history.get(4).content());
        assertEquals(2, usage.size(), "两次摘要响应各记录一次用量");
    }

    private static List<LlmClient.Message> twoOldTurnsPlusTail() {
        return new ArrayList<>(List.of(
                LlmClient.Message.system("SYSTEM"),
                LlmClient.Message.user("OLD_USER " + "a".repeat(1_990)),
                LlmClient.Message.assistant("OLD_ASSISTANT " + "b".repeat(1_990)),
                LlmClient.Message.user("TAIL_USER " + "c".repeat(80)),
                LlmClient.Message.assistant("TAIL_ASSISTANT " + "d".repeat(80))));
    }

    private static TokenUsageRecorder usageRecorder(List<int[]> usage) {
        return (input, output, cached) -> usage.add(new int[]{input, output, cached});
    }

    private static String structuredHistory(String marker) {
        return "## 当前目标与成功条件\n" + marker + "\n"
                + "## 用户要求与已确认决定\n保留要求\n"
                + "## 已完成工作及证据\n已完成\n"
                + "## 未解决问题与下一步\n继续\n";
    }

    private static String structuredTurnPrefix(String marker) {
        return "## Original Request\n" + marker + "\n"
                + "## Early Progress\n" + marker + " progress\n"
                + "## Context for Suffix\n" + marker + " context\n"
                + "## Modified Files\n" + marker + " files\n"
                + "## Tool Outcomes\n" + marker + " outcomes\n"
                + "## Remaining Work\n" + marker + " work\n"
                + "## Constraints\n" + marker + " constraints\n";
    }

    private static int occurrences(String text, String needle) {
        int count = 0;
        for (int index = 0; (index = text.indexOf(needle, index)) >= 0; index += needle.length()) {
            count++;
        }
        return count;
    }

    private static int occurrenceOfSummaryMessages(List<LlmClient.Message> history) {
        int count = 0;
        for (LlmClient.Message message : history) {
            if (CompactionMessages.isSummaryMessage(message)) {
                count++;
            }
        }
        return count;
    }

    @FunctionalInterface
    private interface Responder {
        String respond(String prompt) throws IOException;
    }

    private static final class ScriptedSummaryClient implements LlmClient {
        private final Responder responder;
        private final List<String> prompts = new ArrayList<>();

        private ScriptedSummaryClient(Responder responder) {
            this.responder = responder;
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            String prompt = messages.size() > 1 && messages.get(1) != null
                    ? messages.get(1).content() : "";
            prompts.add(prompt);
            String content = responder.respond(prompt);
            return new ChatResponse("assistant", content, null, List.of(),
                    30, 12, 4, null, true, "stop");
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener)
                throws IOException {
            return chat(messages, tools);
        }

        @Override
        public String getModelName() {
            return "fake-summary-model";
        }

        @Override
        public String getProviderName() {
            return "fake";
        }
    }
}
