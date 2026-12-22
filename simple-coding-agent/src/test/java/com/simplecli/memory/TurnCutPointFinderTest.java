package com.simplecli.memory;

import com.simplecli.llm.LlmClient;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.ToIntFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TurnCutPointFinderTest {

    private static final ToIntFunction<LlmClient.Message> CONTENT_LENGTH =
            message -> message.content() == null ? 1 : message.content().length();

    @Test
    void emptyHistoryKeepsEverything() {
        CutPoint cut = TurnCutPointFinder.findCutPoint(List.of(), 0, 100, CONTENT_LENGTH);

        assertEquals(0, cut.firstKeptEntryIndex());
        assertEquals(-1, cut.turnStartIndex());
        assertFalse(cut.splitTurn());
        assertTrue(cut.keepsEverything(0));
    }

    @Test
    void singleOversizedUserMessageHasNoValidCutPoint() {
        List<LlmClient.Message> history = List.of(
                LlmClient.Message.system("S"),
                LlmClient.Message.user("u".repeat(500)));

        CutPoint cut = TurnCutPointFinder.findCutPoint(history, 1, 10, CONTENT_LENGTH);

        assertEquals(1, cut.firstKeptEntryIndex());
        assertTrue(cut.keepsEverything(1));
        assertFalse(cut.splitTurn());
    }

    @Test
    void cutsAtUserBoundaryForNormalMultiTurnConversation() {
        List<LlmClient.Message> history = List.of(
                LlmClient.Message.system("S"),
                LlmClient.Message.user("u".repeat(100)),
                LlmClient.Message.assistant("a".repeat(100)),
                LlmClient.Message.user("u".repeat(100)),
                LlmClient.Message.assistant("a".repeat(100)),
                LlmClient.Message.user("u".repeat(10)),
                LlmClient.Message.assistant("a".repeat(10)));

        CutPoint cut = TurnCutPointFinder.findCutPoint(history, 1, 15, CONTENT_LENGTH);

        assertEquals(5, cut.firstKeptEntryIndex());
        assertEquals(5, cut.turnStartIndex());
        assertFalse(cut.splitTurn());
        assertTrue(ConversationHistoryCompactor.isProtocolValidSuffix(
                history.subList(cut.firstKeptEntryIndex(), history.size())));
    }

    @Test
    void cutInsideTurnReportsSplitTurnAndKeepsToolPairInSuffix() {
        LlmClient.ToolCall call = new LlmClient.ToolCall(
                "call-1", new LlmClient.ToolCall.Function("read_file", "{\"path\":\"a.txt\"}"));
        List<LlmClient.Message> history = List.of(
                LlmClient.Message.system("S"),
                LlmClient.Message.user("u".repeat(10)),
                LlmClient.Message.assistant("a".repeat(10)),
                LlmClient.Message.user("u".repeat(100)),
                LlmClient.Message.assistant(null, "c".repeat(10), List.of(call)),
                LlmClient.Message.tool("call-1", "t".repeat(50)),
                LlmClient.Message.assistant("f".repeat(10)));

        CutPoint cut = TurnCutPointFinder.findCutPoint(history, 1, 70, CONTENT_LENGTH);

        assertEquals(4, cut.firstKeptEntryIndex());
        assertEquals(3, cut.turnStartIndex());
        assertTrue(cut.splitTurn());
        List<LlmClient.Message> kept = history.subList(cut.firstKeptEntryIndex(), history.size());
        assertEquals("assistant", kept.get(0).role());
        assertEquals("tool", kept.get(1).role());
        assertEquals("call-1", kept.get(1).toolCallId());
        assertTrue(ConversationHistoryCompactor.isProtocolValidSuffix(kept));
    }

    @Test
    void hugeTrailingToolResultFallsBackToLastLegalCutPoint() {
        LlmClient.ToolCall call = new LlmClient.ToolCall(
                "call-1", new LlmClient.ToolCall.Function("read_file", "{}"));
        List<LlmClient.Message> history = List.of(
                LlmClient.Message.system("S"),
                LlmClient.Message.user("u".repeat(100)),
                LlmClient.Message.assistant(null, "c".repeat(10), List.of(call)),
                LlmClient.Message.tool("call-1", "t".repeat(500)));

        CutPoint cut = TurnCutPointFinder.findCutPoint(history, 1, 100, CONTENT_LENGTH);

        assertEquals(2, cut.firstKeptEntryIndex());
        assertEquals(1, cut.turnStartIndex());
        assertTrue(cut.splitTurn());
        assertTrue(ConversationHistoryCompactor.isProtocolValidSuffix(
                history.subList(cut.firstKeptEntryIndex(), history.size())));
    }

    @Test
    void parallelToolCallsWithOutOfOrderResultsRemainPaired() {
        LlmClient.ToolCall first = new LlmClient.ToolCall(
                "call-a", new LlmClient.ToolCall.Function("read_file", "{\"path\":\"a\"}"));
        LlmClient.ToolCall second = new LlmClient.ToolCall(
                "call-b", new LlmClient.ToolCall.Function("read_file", "{\"path\":\"b\"}"));
        List<LlmClient.Message> history = List.of(
                LlmClient.Message.system("S"),
                LlmClient.Message.user("u".repeat(100)),
                LlmClient.Message.assistant(null, "c".repeat(10), List.of(first, second)),
                LlmClient.Message.tool("call-b", "b".repeat(300)),
                LlmClient.Message.tool("call-a", "a".repeat(300)),
                LlmClient.Message.assistant("done"));

        // 尾部三条（乱序结果 b、a 与最终回答）合计 604 token，小于 610，切点才会落到发起并行调用的 assistant 上。
        CutPoint cut = TurnCutPointFinder.findCutPoint(history, 1, 610, CONTENT_LENGTH);

        assertEquals(2, cut.firstKeptEntryIndex());
        assertTrue(cut.splitTurn());
        assertTrue(ConversationHistoryCompactor.isProtocolValidSuffix(
                history.subList(cut.firstKeptEntryIndex(), history.size())));
    }

    @Test
    void noLegalCutPointKeepsEverythingInsteadOfSplittingToolResult() {
        List<LlmClient.Message> history = List.of(
                LlmClient.Message.system("S"),
                LlmClient.Message.tool("orphan", "t".repeat(500)));

        CutPoint cut = TurnCutPointFinder.findCutPoint(history, 1, 10, CONTENT_LENGTH);

        assertEquals(1, cut.firstKeptEntryIndex());
        assertTrue(cut.keepsEverything(1));
        assertFalse(cut.splitTurn());
    }

    @Test
    void injectedUserMessagesAreNotTurnStartsOrCutPoints() {
        LlmClient.Message skillInjection = LlmClient.Message.user(
                InternalUserMessages.SKILL_INJECTION_MARKER + "\n## 已加载 Skill：demo（来源：test）\n正文");
        LlmClient.Message reminder = LlmClient.Message.user(InternalUserMessages.RUNAWAY_REMINDER_PREFIX + " 换思路");

        assertFalse(CompactionMessages.isCutPointMessage(skillInjection));
        assertFalse(CompactionMessages.isCutPointMessage(reminder));
        assertFalse(CompactionMessages.isTurnStartMessage(skillInjection));
        assertFalse(CompactionMessages.isTurnStartMessage(reminder));
        assertTrue(CompactionMessages.isCutPointMessage(LlmClient.Message.user("真实用户输入")));
    }

    @Test
    void existingSummaryMessageIsRecognizedAsTurnStart() {
        LlmClient.Message summary = LlmClient.Message.user(
                CompactionMessages.HISTORY_SUMMARY_PREFIX + "\n## 当前目标与成功条件\n继续");

        assertTrue(CompactionMessages.isCutPointMessage(summary));
        assertTrue(CompactionMessages.isTurnStartMessage(summary));
        assertTrue(CompactionMessages.isSummaryMessage(summary));
    }

    @Test
    void estimatesEachMessageInRangeOnlyOnce() {
        List<LlmClient.Message> history = new ArrayList<>();
        history.add(LlmClient.Message.system("S"));
        for (int i = 0; i < 6; i++) {
            history.add(LlmClient.Message.user("u".repeat(50)));
            history.add(LlmClient.Message.assistant("a".repeat(50)));
        }
        AtomicInteger calls = new AtomicInteger();
        ToIntFunction<LlmClient.Message> countingEstimator = message -> {
            calls.incrementAndGet();
            return CONTENT_LENGTH.applyAsInt(message);
        };

        TurnCutPointFinder.findCutPoint(history, 1, 120, countingEstimator);

        assertEquals(history.size() - 1, calls.get());
    }

    @Test
    void defaultEstimatorSkipsSystemPrefix() {
        List<LlmClient.Message> history = List.of(
                LlmClient.Message.system("system prompt"),
                LlmClient.Message.user("q".repeat(2_000)),
                LlmClient.Message.assistant("a".repeat(2_000)),
                LlmClient.Message.user("latest question"),
                LlmClient.Message.assistant("latest answer"));

        CutPoint cut = TurnCutPointFinder.findCutPoint(history, 10);

        assertTrue(cut.firstKeptEntryIndex() >= 1);
        assertTrue(ConversationHistoryCompactor.isProtocolValidSuffix(
                history.subList(cut.firstKeptEntryIndex(), history.size())));
    }
}
