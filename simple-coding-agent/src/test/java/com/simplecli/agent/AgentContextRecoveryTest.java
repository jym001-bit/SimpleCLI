package com.simplecli.agent;

import com.simplecli.ai.runtime.CancellationContext;
import com.simplecli.ai.runtime.CancellationToken;
import com.simplecli.context.CompactionSettings;
import com.simplecli.core.ToolExecutionResult;
import com.simplecli.core.ToolInvocation;
import com.simplecli.history.ConversationLedger;
import com.simplecli.history.SessionResume;
import com.simplecli.hitl.ApprovalRequest;
import com.simplecli.hitl.ApprovalResult;
import com.simplecli.llm.LlmClient;
import com.simplecli.memory.CompactionMessages;
import com.simplecli.render.Renderer;
import com.simplecli.tool.ToolRegistry;
import com.simplecli.tui.StatusInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 被动上下文溢出恢复的 ReAct 集成测试：使用可控制返回顺序的 FakeLlmClient，不调用真实模型。
 *
 * <p>覆盖成功恢复、二次溢出停止、普通网络/鉴权错误不走恢复、截断恢复、流式已交付不重试、
 * 压缩/重试期间取消回滚、阈值正常压缩以及多 Agent 并行隔离。</p>
 */
class AgentContextRecoveryTest {

    private static final CompactionSettings RECOVERY_SETTINGS =
            new CompactionSettings(true, true, 16_384, 40);
    private static final String SEED_INPUT = "seed question " + "q".repeat(500);
    private static final String SECOND_INPUT = "second question";

    @Test
    void steeringBeforeToolDispatchPreservesProtocolAndSkipsOldBatch(@TempDir Path tempDir) throws Exception {
        Environment env = environment(tempDir, "steering");
        var input = new com.simplecli.runtime.InteractiveInput();
        try (var root = new com.simplecli.runtime.RootTaskScope(); var binding = root.bind()) {
            root.attachInteractiveInput(input);
            root.enableSteering();
            env.client.enqueue((messages, tools, listener) -> {
                "/steer only analyze".chars().forEach(c -> input.accept(c, root.taskId(), true));
                input.accept(13, root.taskId(), true);
                return toolCallResponse("old", "read_file", "{\"path\":\"a.txt\"}", 30, 10);
            });
            env.client.enqueue((messages, tools, listener) -> {
                assertProtocolValid(messages.subList(1, messages.size()));
                assertTrue(messages.stream().anyMatch(m -> "user".equals(m.role())
                        && "only analyze".equals(m.content())));
                return textResponse("analysis complete", 40, 10, 0);
            });
            assertEquals(ExecutionOutcome.Reason.COMPLETED, env.agent.runWithOutcome("inspect").reason());
            assertTrue(env.registry.executions.isEmpty());
            assertEquals(null, input.next());
        }
    }

    @Test
    void steeringDuringFinalAnswerContinuesAtNextModelBoundary(@TempDir Path tempDir) throws Exception {
        Environment env = environment(tempDir, "steering-final");
        var input = new com.simplecli.runtime.InteractiveInput();
        try (var root = new com.simplecli.runtime.RootTaskScope(); var binding = root.bind()) {
            root.attachInteractiveInput(input);
            root.enableSteering();
            env.client.enqueue((messages, tools, listener) -> {
                "/steer add detail".chars().forEach(c -> input.accept(c, root.taskId(), true));
                input.accept(13, root.taskId(), true);
                return textResponse("first answer", 30, 10, 0);
            });
            env.client.enqueue((messages, tools, listener) -> {
                assertTrue(messages.stream().anyMatch(m -> "add detail".equals(m.content())));
                return textResponse("detailed answer", 40, 10, 0);
            });
            assertEquals("detailed answer", env.agent.runWithOutcome("inspect").content());
            assertEquals(null, input.next());
        }
    }

    @Test
    void overflowRecoveryCompactsOnceRetriesAndKeepsToolAndUserMessagesUnique(@TempDir Path tempDir) throws Exception {
        Environment env = environment(tempDir, "recovery-success");
        seedConversation(env);

        ScriptedClient client = env.client;
        client.enqueueFailure(new IOException("maximum context length exceeded for model"));
        client.enqueue(summaryResponse(100, 20, 5));
        client.enqueue(textResponse("recovered answer", 300, 40, 10));

        int normalBefore = client.normalRequests.size();
        int summaryBefore = client.summaryRequests.size();
        int[] tokensBefore = tokenStats(env.agent);

        ExecutionOutcome outcome = env.agent.runWithOutcome(SECOND_INPUT);

        assertEquals(ExecutionOutcome.Reason.COMPLETED, outcome.reason());
        assertTrue(outcome.content().contains("recovered answer"));
        assertEquals(1, env.registry.executions.size(), "已成功执行的工具不能因恢复而重复执行");
        assertEquals(2, client.normalRequests.size() - normalBefore, "一次失败请求 + 一次重试成功请求");
        assertEquals(1, client.summaryRequests.size() - summaryBefore, "一次独立恢复只压缩一次");

        List<LlmClient.Message> history = env.agent.getConversationHistory();
        assertEquals(List.of("system", "user", "assistant", "user", "assistant"), roles(history));
        long userOccurrences = history.stream()
                .filter(message -> "user".equals(message.role()))
                .filter(message -> SECOND_INPUT.equals(message.content()))
                .count();
        assertEquals(1, userOccurrences, "用户消息只能保留一次，不能重复添加");
        assertTrue(CompactionMessages.isSummaryMessage(history.get(1)));
        assertTrue(history.get(1).content().contains(CompactionMessages.TURN_PREFIX_SUMMARY_PREFIX));
        assertEquals("seed answer", history.get(2).content(), "已完成的回答保留在近期区域 C");
        assertEquals(SECOND_INPUT, history.get(3).content());
        assertEquals("recovered answer", history.get(4).content());
        assertProtocolValid(history.subList(1, history.size()));

        int[] tokensAfter = tokenStats(env.agent);
        assertEquals(400, tokensAfter[0] - tokensBefore[0], "摘要 100 + 重试 300，各记一次");
        assertEquals(60, tokensAfter[1] - tokensBefore[1], "摘要 20 + 重试 40，各记一次");
        assertEquals(1, client.summaryPrompts.size(), "只发送了一次摘要请求");
        assertTrue(client.summaryPrompts.get(0).contains(SEED_INPUT));

        List<ConversationLedger.Entry> entries = env.ledger.readAll();
        ConversationLedger.Entry checkpoint = entries.stream()
                .filter(entry -> ConversationLedger.VIEW_CHECKPOINT_EVENT.equals(entry.event()))
                .filter(entry -> "overflow_recovery".equals(entry.source()))
                .findFirst().orElse(null);
        assertNotNull(checkpoint, "恢复后必须写 view_checkpoint 供 /resume 重建");
        assertEquals("overflow", checkpoint.metadata().get("reason"));
        assertEquals("overflow", checkpoint.metadata().get("trigger"));
        assertEquals("turn_prefix_summary", checkpoint.metadata().get("strategy"));
        assertEquals(Boolean.TRUE, checkpoint.metadata().get("splitTurn"));
        String firstKeptId = String.valueOf(checkpoint.metadata().get("firstKeptMessageId"));
        assertFalse(firstKeptId.isBlank());
        ConversationLedger.Entry compaction = entries.stream()
                .filter(entry -> "compaction".equals(entry.event()))
                .filter(entry -> "overflow_recovery".equals(entry.source()))
                .findFirst().orElse(null);
        assertNotNull(compaction, "恢复元数据应写入 append-only 会话日志");
        assertEquals(1, ((Number) compaction.metadata().get("recoveryAttempts")).intValue());
        assertNotNull(compaction.metadata().get("durationMs"));
        assertTrue(entries.stream().anyMatch(entry -> entry.message() != null
                && SEED_INPUT.equals(entry.message().content())), "原始日志不能因压缩被破坏");
        assertTrue(entries.stream().anyMatch(entry -> entry.message() != null
                && SECOND_INPUT.equals(entry.message().content())));

        // 溢出恢复写入的检查点必须能被 /resume 原样还原，且恢复出来的会话不会重放工具。
        SessionResume.RestoredConversation restored = SessionResume.load(
                env.ledger.file().getParent(), env.project.toString(),
                "current-session", "recovery-success").orElseThrow();
        assertEquals(history.subList(1, history.size()), restored.messages());
        assertEquals(0, restored.droppedTrailingMessages());
        assertTrue(restored.messages().stream().noneMatch(message -> "tool".equals(message.role())),
                "恢复会话只重建上下文，不重放工具结果之外的副作用");
        assertEquals(1, restored.messages().stream()
                .filter(message -> "recovered answer".equals(message.content())).count());
    }

    @Test
    void secondOverflowAfterRecoveryStopsWithoutInfiniteRetry(@TempDir Path tempDir) throws Exception {
        Environment env = environment(tempDir, "double-overflow");
        seedConversation(env);
        ScriptedClient client = env.client;
        client.enqueueFailure(new IOException("maximum context length exceeded"));
        client.enqueue(summaryResponse(50, 10, 0));
        client.enqueueFailure(new IOException("context_length_exceeded on retry"));

        int normalBefore = client.normalRequests.size();
        int summaryBefore = client.summaryRequests.size();

        ExecutionOutcome outcome = env.agent.runWithOutcome(SECOND_INPUT);

        assertEquals(ExecutionOutcome.Reason.MODEL_ERROR, outcome.reason());
        assertTrue(outcome.content().contains("已完成一次压缩重试后仍然超出"), outcome.content());
        assertEquals(2, client.normalRequests.size() - normalBefore, "失败请求与一次重试后停止");
        assertEquals(1, client.summaryRequests.size() - summaryBefore, "第二次溢出不再触发新的压缩");
        assertEquals(1, env.registry.executions.size());
        List<LlmClient.Message> history = env.agent.getConversationHistory();
        assertTrue(CompactionMessages.isSummaryMessage(history.get(1)));
        assertEquals(1, history.stream().filter(message -> SECOND_INPUT.equals(message.content())).count());
    }

    @Test
    void networkFailureDoesNotEnterOverflowRecovery(@TempDir Path tempDir) throws Exception {
        Environment env = environment(tempDir, "network-error");
        seedConversation(env);
        ScriptedClient client = env.client;
        client.enqueueFailure(new SocketTimeoutException("read timed out"));

        int normalBefore = client.normalRequests.size();
        int summaryBefore = client.summaryRequests.size();

        ExecutionOutcome outcome = env.agent.runWithOutcome(SECOND_INPUT);

        assertEquals(ExecutionOutcome.Reason.MODEL_ERROR, outcome.reason());
        assertTrue(outcome.content().contains("read timed out"), outcome.content());
        assertEquals(1, client.normalRequests.size() - normalBefore);
        assertEquals(0, client.summaryRequests.size() - summaryBefore, "网络异常不能走溢出压缩恢复");
        assertEquals(1, env.registry.executions.size());
        assertEquals(0, countRecoveryCheckpoints(env.ledger));
    }

    @Test
    void authenticationFailureDoesNotEnterOverflowRecovery(@TempDir Path tempDir) throws Exception {
        Environment env = environment(tempDir, "auth-error");
        seedConversation(env);
        ScriptedClient client = env.client;
        client.enqueueFailure(new IOException("HTTP 401 Unauthorized: invalid api key"));

        int normalBefore = client.normalRequests.size();
        int summaryBefore = client.summaryRequests.size();

        ExecutionOutcome outcome = env.agent.runWithOutcome(SECOND_INPUT);

        assertEquals(ExecutionOutcome.Reason.MODEL_ERROR, outcome.reason());
        assertTrue(outcome.content().contains("invalid api key"), outcome.content());
        assertEquals(1, client.normalRequests.size() - normalBefore);
        assertEquals(0, client.summaryRequests.size() - summaryBefore, "认证失败不能触发压缩恢复");
        assertEquals(0, countRecoveryCheckpoints(env.ledger));
    }

    @Test
    void truncatedResponseRecoversWithoutAppendingIncompleteOutput(@TempDir Path tempDir) throws Exception {
        Environment env = environment(tempDir, "truncated");
        seedConversation(env);
        ScriptedClient client = env.client;
        client.enqueue(truncatedResponse("TRUNCATED_PARTIAL", 120, 30));
        client.enqueue(summaryResponse(40, 8, 0));
        client.enqueue(textResponse("recovered after truncation", 80, 16, 0));

        int normalBefore = client.normalRequests.size();
        int summaryBefore = client.summaryRequests.size();

        ExecutionOutcome outcome = env.agent.runWithOutcome(SECOND_INPUT);

        assertEquals(ExecutionOutcome.Reason.COMPLETED, outcome.reason(), outcome.content());
        assertTrue(outcome.content().contains("recovered after truncation"));
        assertEquals(2, client.normalRequests.size() - normalBefore);
        assertEquals(1, client.summaryRequests.size() - summaryBefore);
        List<LlmClient.Message> history = env.agent.getConversationHistory();
        assertTrue(history.stream().noneMatch(message ->
                message.content() != null && message.content().contains("TRUNCATED_PARTIAL")),
                "被截断的响应不能污染恢复后的上下文");
        assertEquals("recovered after truncation", history.get(history.size() - 1).content());
        ConversationLedger.Entry checkpoint = recoveryCheckpoint(env.ledger);
        assertNotNull(checkpoint);
        assertEquals("truncated_response", checkpoint.metadata().get("trigger"));
    }

    @Test
    void streamedOverflowIsNotRetriedToAvoidDuplicateOutput(@TempDir Path tempDir) throws Exception {
        Environment env = environment(tempDir, "streamed-overflow");
        seedConversation(env);
        ScriptedClient client = env.client;
        client.enqueue((messages, tools, listener) -> {
            listener.onContentDelta("已输出一半的正文");
            throw new IOException("maximum context length exceeded");
        });

        int normalBefore = client.normalRequests.size();
        int summaryBefore = client.summaryRequests.size();

        ExecutionOutcome outcome = env.agent.runWithOutcome(SECOND_INPUT);

        assertEquals(ExecutionOutcome.Reason.MODEL_ERROR, outcome.reason());
        assertEquals(1, client.normalRequests.size() - normalBefore);
        assertEquals(0, client.summaryRequests.size() - summaryBefore, "已交付增量文本后不能再重试");
        assertEquals(0, countRecoveryCheckpoints(env.ledger));
    }

    @Test
    void streamedTruncatedResponseIsNotRetried(@TempDir Path tempDir) throws Exception {
        Environment env = environment(tempDir, "streamed-truncated");
        seedConversation(env);
        ScriptedClient client = env.client;
        client.enqueue((messages, tools, listener) -> {
            listener.onContentDelta("streamed partial");
            return truncatedResponse("TRUNCATED_CONTENT", 100, 20);
        });

        int normalBefore = client.normalRequests.size();
        int summaryBefore = client.summaryRequests.size();

        ExecutionOutcome outcome = env.agent.runWithOutcome(SECOND_INPUT);

        assertEquals(ExecutionOutcome.Reason.COMPLETED, outcome.reason());
        assertEquals("TRUNCATED_CONTENT", outcome.content());
        assertEquals(1, client.normalRequests.size() - normalBefore);
        assertEquals(0, client.summaryRequests.size() - summaryBefore, "流式已交付增量时不重试");
    }

    @Test
    void cancellationDuringCompactionRestoresOriginalHistory(@TempDir Path tempDir) throws Exception {
        Environment env = environment(tempDir, "cancel-compaction");
        seedConversation(env);
        List<LlmClient.Message> seedHistory = List.copyOf(env.agent.getConversationHistory());
        ScriptedClient client = env.client;
        CancellationToken token = CancellationContext.startRun();
        try (var ignored = CancellationContext.bind(token)) {
            client.enqueueFailure(new IOException("maximum context length exceeded"));
            client.enqueue((messages, tools, listener) -> {
                token.cancel();
                return summaryResponse(50, 10, 0);
            });
            int normalBefore = client.normalRequests.size();
            int summaryBefore = client.summaryRequests.size();

            ExecutionOutcome outcome = env.agent.runWithOutcome(SECOND_INPUT);

            assertEquals(ExecutionOutcome.Reason.CANCELLED, outcome.reason());
            List<LlmClient.Message> history = env.agent.getConversationHistory();
            assertEquals(seedHistory.size() + 1, history.size(), "取消后恢复原始上下文（仅追加本轮用户输入）");
            assertEquals(seedHistory.get(0), history.get(0));
            assertEquals("seed answer", history.get(history.size() - 2).content());
            assertEquals(SECOND_INPUT, history.get(history.size() - 1).content());
            assertEquals(1, client.normalRequests.size() - normalBefore);
            assertEquals(1, client.summaryRequests.size() - summaryBefore);
            assertEquals(0, countRecoveryCheckpoints(env.ledger), "取消的压缩不应提交检查点");
        } finally {
            CancellationContext.clear(token);
        }
    }

    @Test
    void cancellationDuringRecoveryRetryDoesNotAppendResponse(@TempDir Path tempDir) throws Exception {
        Environment env = environment(tempDir, "cancel-retry");
        seedConversation(env);
        ScriptedClient client = env.client;
        CancellationToken token = CancellationContext.startRun();
        try (var ignored = CancellationContext.bind(token)) {
            client.enqueueFailure(new IOException("maximum context length exceeded"));
            client.enqueue(summaryResponse(50, 10, 0));
            client.enqueue((messages, tools, listener) -> {
                token.cancel();
                return textResponse("should not be appended", 90, 20, 0);
            });

            ExecutionOutcome outcome = env.agent.runWithOutcome(SECOND_INPUT);

            assertEquals(ExecutionOutcome.Reason.CANCELLED, outcome.reason());
            List<LlmClient.Message> history = env.agent.getConversationHistory();
            assertTrue(history.stream().noneMatch(message ->
                    message.content() != null && message.content().contains("should not be appended")),
                    "取消后到达的响应不能进入历史");
            assertEquals(1, countRecoveryCheckpoints(env.ledger), "压缩本身已提交，但重试响应不得回填");
            assertEquals(1, env.registry.executions.size());
        } finally {
            CancellationContext.clear(token);
        }
    }

    @Test
    void normalThresholdCompactionDoesNotRepeatCompletedAnswer(@TempDir Path tempDir) throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("project"));
        FixedWindowClient client = new FixedWindowClient(16_000);
        StubToolRegistry registry = new StubToolRegistry(project);
        registry.toolResultText = "HUGE_TOOL_RESULT " + "z".repeat(8_000);
        Agent agent = new Agent(client, registry);
        agent.setRenderer(new SilentRenderer());
        // 16k 窗口：ContextProfile 触发阈值约 10k；keepRecentTokens 配置为 40，切点落在旧历史与近期区域之间。
        agent.setCompactionSettings(RECOVERY_SETTINGS);
        agent.resumeConversation("threshold-seed", List.of(
                LlmClient.Message.user("prior work " + "p".repeat(50_000)),
                LlmClient.Message.assistant("prior answer one"),
                LlmClient.Message.user("recent question " + "r".repeat(300)),
                LlmClient.Message.assistant("recent answer")));
        // 主动压缩发生在 prepareIteration、模型调用之前，所以摘要响应排在第一个。
        client.enqueue(historySummaryResponse(30, 8, 0));
        client.enqueue(toolCallResponse("call-big", "read_file", "{\"path\":\"big.txt\"}", 10, 2));
        client.enqueue(textResponse("final after compaction", 40, 8, 0));

        ExecutionOutcome outcome = agent.runWithOutcome("now inspect file");

        assertEquals(ExecutionOutcome.Reason.COMPLETED, outcome.reason(), outcome.content());
        assertEquals("final after compaction", outcome.content());
        assertEquals(2, client.normalRequests.size(), "工具轮 + 最终回答；压缩后不重复请求最终回答");
        assertEquals(1, client.summaryRequests.size(), "达到阈值只压缩一次");
        assertEquals(1, registry.executions.size());
        List<LlmClient.Message> history = agent.getConversationHistory();
        assertEquals(List.of("system", "user", "assistant", "user", "assistant", "user",
                "assistant", "tool", "assistant"), roles(history));
        assertTrue(CompactionMessages.isSummaryMessage(history.get(1)));
        assertEquals(CompactionMessages.SUMMARY_ACK, history.get(2).content());
        assertEquals("recent question " + "r".repeat(300), history.get(3).content(),
                "近期保留区必须原样保留");
        assertEquals("recent answer", history.get(4).content());
        assertEquals("now inspect file", history.get(5).content());
        assertEquals("assistant", history.get(6).role());
        assertEquals("call-big", history.get(6).toolCalls().get(0).id());
        assertEquals("call-big", history.get(7).toolCallId());
        assertTrue(history.get(7).content().contains("HUGE_TOOL_RESULT"));
        assertEquals("final after compaction", history.get(8).content());
        assertEquals(1, history.stream()
                .filter(message -> "final after compaction".equals(message.content())).count(),
                "最终回答只出现一次");
        assertProtocolValid(history.subList(1, history.size()));
    }

    @Test
    void parallelAgentsKeepRecoveryStateIsolated(@TempDir Path tempDir) throws Exception {
        Path dirA = Files.createDirectories(tempDir.resolve("a"));
        Path dirB = Files.createDirectories(tempDir.resolve("b"));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ParallelResult> futureA = pool.submit(() -> runRecoveryScenario(dirA, "answer-A"));
            Future<ParallelResult> futureB = pool.submit(() -> runRecoveryScenario(dirB, "answer-B"));
            ParallelResult a = futureA.get(30, TimeUnit.SECONDS);
            ParallelResult b = futureB.get(30, TimeUnit.SECONDS);

            assertEquals(ExecutionOutcome.Reason.COMPLETED, a.outcome().reason());
            assertEquals(ExecutionOutcome.Reason.COMPLETED, b.outcome().reason());
            assertTrue(a.outcome().content().contains("answer-A"));
            assertTrue(b.outcome().content().contains("answer-B"));
            assertEquals(1, a.toolExecutions());
            assertEquals(1, b.toolExecutions());
            assertEquals(1, a.summaryCalls());
            assertEquals(1, b.summaryCalls());
            assertFalse(a.outcome().content().contains("answer-B"));
            assertFalse(b.outcome().content().contains("answer-A"));
        } finally {
            pool.shutdownNow();
        }
    }

    private static ParallelResult runRecoveryScenario(Path project, String finalAnswer) throws Exception {
        Environment env = environment(project, "parallel-" + project.getFileName());
        seedConversation(env);
        env.client.enqueueFailure(new IOException("maximum context length exceeded"));
        env.client.enqueue(summaryResponse(30, 8, 0));
        env.client.enqueue(textResponse(finalAnswer, 40, 8, 0));
        ExecutionOutcome outcome = env.agent.runWithOutcome(SECOND_INPUT);
        return new ParallelResult(outcome, env.registry.executions.size(),
                env.client.summaryRequests.size());
    }

    private record ParallelResult(ExecutionOutcome outcome, int toolExecutions, int summaryCalls) {
    }

    private static void seedConversation(Environment env) {
        env.client.enqueue(toolCallResponse("call-seed", "read_file", "{\"path\":\"seed.txt\"}", 20, 5));
        env.client.enqueue(textResponse("seed answer", 15, 4, 0));
        ExecutionOutcome outcome = env.agent.runWithOutcome(SEED_INPUT);
        assertEquals(ExecutionOutcome.Reason.COMPLETED, outcome.reason(), outcome.content());
        assertEquals(1, env.registry.executions.size());
    }

    private static Environment environment(Path project, String sessionId) throws Exception {
        Path projectDir = Files.createDirectories(project);
        StubToolRegistry registry = new StubToolRegistry(projectDir);
        ScriptedClient client = new ScriptedClient();
        Agent agent = new Agent(client, registry);
        agent.setRenderer(new SilentRenderer());
        agent.setCompactionSettings(RECOVERY_SETTINGS);
        ConversationLedger ledger = ConversationLedger.open(projectDir.resolve("history"), sessionId);
        agent.setConversationLedger(ledger);
        SessionResume.recordSessionStart(ledger, projectDir.toString());
        return new Environment(agent, client, registry, ledger, projectDir);
    }

    private static int countRecoveryCheckpoints(ConversationLedger ledger) throws IOException {
        return (int) ledger.readAll().stream()
                .filter(entry -> ConversationLedger.VIEW_CHECKPOINT_EVENT.equals(entry.event()))
                .filter(entry -> "overflow_recovery".equals(entry.source()))
                .count();
    }

    private static ConversationLedger.Entry recoveryCheckpoint(ConversationLedger ledger) throws IOException {
        return ledger.readAll().stream()
                .filter(entry -> ConversationLedger.VIEW_CHECKPOINT_EVENT.equals(entry.event()))
                .filter(entry -> "overflow_recovery".equals(entry.source()))
                .findFirst().orElse(null);
    }

    private static int[] tokenStats(Agent agent) {
        String status = agent.getMemoryManager().getSystemStatus();
        Matcher matcher = Pattern.compile("总输入: (\\d+) \\| 总输出: (\\d+)").matcher(status);
        assertTrue(matcher.find(), status);
        return new int[]{Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2))};
    }

    private static void assertProtocolValid(List<LlmClient.Message> history) {
        if (history.isEmpty() || "tool".equals(history.get(0).role())) {
            throw new AssertionError("恢复后的消息不能以 tool 开头");
        }
        Set<String> pending = new LinkedHashSet<>();
        Set<String> seen = new LinkedHashSet<>();
        for (LlmClient.Message message : history) {
            if ("system".equals(message.role())) {
                throw new AssertionError("恢复后的可恢复消息段不应包含 system");
            }
            if ("assistant".equals(message.role())) {
                if (!pending.isEmpty()) {
                    throw new AssertionError("上一批 tool_call 未收齐结果就出现新的 assistant 消息");
                }
                if (message.toolCalls() != null) {
                    for (LlmClient.ToolCall call : message.toolCalls()) {
                        pending.add(call.id());
                        seen.add(call.id());
                    }
                }
            } else if ("tool".equals(message.role())) {
                if (!seen.contains(message.toolCallId())) {
                    throw new AssertionError("孤立 tool 结果: " + message.toolCallId());
                }
                pending.remove(message.toolCallId());
            }
        }
        if (!pending.isEmpty()) {
            throw new AssertionError("存在未返回结果的 tool_call: " + pending);
        }
    }

    private static List<String> roles(List<LlmClient.Message> history) {
        return history.stream().map(LlmClient.Message::role).toList();
    }

    private static LlmClient.ChatResponse textResponse(String content, int in, int out, int cached) {
        return new LlmClient.ChatResponse("assistant", content, null, List.of(),
                in, out, cached, null, true, "stop");
    }

    private static LlmClient.ChatResponse toolCallResponse(String id, String name, String args,
                                                           int in, int out) {
        return new LlmClient.ChatResponse("assistant", "", null,
                List.of(new LlmClient.ToolCall(id, new LlmClient.ToolCall.Function(name, args))),
                in, out, 0, null, true, "tool_calls");
    }

    private static LlmClient.ChatResponse truncatedResponse(String content, int in, int out) {
        return new LlmClient.ChatResponse("assistant", content, null, List.of(),
                in, out, 0, null, true, "length");
    }

    private static LlmClient.ChatResponse summaryResponse(int in, int out, int cached) {
        return new LlmClient.ChatResponse("assistant", structuredTurnPrefix(), null, List.of(),
                in, out, cached, null, true, "stop");
    }

    private static LlmClient.ChatResponse historySummaryResponse(int in, int out, int cached) {
        return new LlmClient.ChatResponse("assistant", structuredHistorySummary(), null, List.of(),
                in, out, cached, null, true, "stop");
    }

    private static String structuredHistorySummary() {
        return "## 当前目标与成功条件\n继续当前任务。\n"
                + "## 用户要求与已确认决定\n保留用户要求。\n"
                + "## 已完成工作及证据\n已读取文件。\n"
                + "## 未解决问题与下一步\n继续回答。\n";
    }

    private static String structuredTurnPrefix() {
        return "## Original Request\n继续当前任务\n"
                + "## Early Progress\n已读取文件\n"
                + "## Context for Suffix\n保留最近消息\n"
                + "## Modified Files\n未修改\n"
                + "## Tool Outcomes\n工具结果已记录\n"
                + "## Remaining Work\n继续回答\n"
                + "## Constraints\n遵守用户要求\n";
    }

    private record Environment(Agent agent, ScriptedClient client, StubToolRegistry registry,
                               ConversationLedger ledger, Path project) {
    }

    @FunctionalInterface
    private interface Step {
        LlmClient.ChatResponse run(List<LlmClient.Message> messages, List<LlmClient.Tool> tools,
                                   LlmClient.StreamListener listener) throws IOException;
    }

    private static final class ScriptedClient implements LlmClient {
        private final Deque<Step> steps = new ArrayDeque<>();
        private final List<List<Message>> normalRequests = new ArrayList<>();
        private final List<List<Message>> summaryRequests = new ArrayList<>();
        private final List<String> summaryPrompts = new ArrayList<>();

        private void enqueue(ChatResponse response) {
            steps.add((messages, tools, listener) -> response);
        }

        private void enqueue(Step step) {
            steps.add(step);
        }

        private void enqueueFailure(IOException failure) {
            steps.add((messages, tools, listener) -> {
                throw failure;
            });
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            return chat(messages, tools, StreamListener.NO_OP);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener)
                throws IOException {
            boolean summary = tools == null && messages != null && messages.size() >= 2
                    && messages.get(0) != null
                    && messages.get(0).content() != null
                    && messages.get(0).content().contains("对话摘要助手");
            if (summary) {
                summaryRequests.add(List.copyOf(messages));
                String prompt = messages.get(1) == null ? "" : messages.get(1).content();
                summaryPrompts.add(prompt == null ? "" : prompt);
            } else {
                normalRequests.add(List.copyOf(messages));
            }
            Step step = steps.poll();
            if (step == null) {
                throw new IOException("missing scripted response");
            }
            return step.run(messages, tools, listener == null ? StreamListener.NO_OP : listener);
        }

        @Override
        public String getModelName() {
            return "fake-model";
        }

        @Override
        public String getProviderName() {
            return "fake-provider";
        }
    }

    /** 固定上下文窗口的假客户端，用于确定性触发主动压缩阈值。 */
    private static final class FixedWindowClient implements LlmClient {
        private final int window;
        private final Deque<Step> steps = new ArrayDeque<>();
        private final List<List<Message>> normalRequests = new ArrayList<>();
        private final List<List<Message>> summaryRequests = new ArrayList<>();

        private FixedWindowClient(int window) {
            this.window = window;
        }

        private void enqueue(ChatResponse response) {
            steps.add((messages, tools, listener) -> response);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            return chat(messages, tools, StreamListener.NO_OP);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener)
                throws IOException {
            boolean summary = tools == null && messages != null && messages.size() >= 2
                    && messages.get(0) != null
                    && messages.get(0).content() != null
                    && messages.get(0).content().contains("对话摘要助手");
            if (summary) {
                summaryRequests.add(List.copyOf(messages));
            } else {
                normalRequests.add(List.copyOf(messages));
            }
            Step step = steps.poll();
            if (step == null) {
                throw new IOException("missing scripted response");
            }
            return step.run(messages, tools, listener == null ? StreamListener.NO_OP : listener);
        }

        @Override
        public int maxContextWindow() {
            return window;
        }

        @Override
        public String getModelName() {
            return "fixed-window";
        }

        @Override
        public String getProviderName() {
            return "fake-provider";
        }
    }

    private static final class StubToolRegistry extends ToolRegistry {
        private final List<ToolInvocation> executions = new ArrayList<>();
        private String toolResultText = "TOOL_OUTPUT " + "x".repeat(1_200);

        private StubToolRegistry(Path project) {
            setProjectPath(project.toString());
        }

        @Override
        public List<ToolExecutionResult> executeTools(List<ToolInvocation> invocations) {
            executions.addAll(invocations);
            List<ToolExecutionResult> results = new ArrayList<>();
            for (ToolInvocation invocation : invocations) {
                results.add(new ToolExecutionResult(
                        invocation.id(), invocation.name(), invocation.argumentsJson(),
                        toolResultText, 1L, false, List.of()));
            }
            return results;
        }
    }

    private static final class SilentRenderer implements Renderer {
        private final PrintStream output = new PrintStream(new ByteArrayOutputStream());

        @Override public void start() { }
        @Override public void close() { output.close(); }
        @Override public PrintStream stream() { return output; }
        @Override public void appendToolCalls(List<LlmClient.ToolCall> calls) { }
        @Override public void appendDiff(String path, String before, String after) { }
        @Override public void updateStatus(StatusInfo status) { }
        @Override public ApprovalResult promptApproval(ApprovalRequest request) {
            return ApprovalResult.reject("test");
        }
        @Override public int openPalette(String title, List<String> items) { return -1; }
    }
}
