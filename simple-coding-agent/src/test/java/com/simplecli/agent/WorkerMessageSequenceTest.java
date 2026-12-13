package com.simplecli.agent;

import com.simplecli.ai.runtime.CancellationContext;
import com.simplecli.ai.runtime.CancellationToken;
import com.simplecli.history.ConversationLedger;
import com.simplecli.llm.LlmClient;
import com.simplecli.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Team Worker 六个场景的固定消息序列基线（阶段 4 迁移前钉住现状）。
 *
 * <p>与 ReactMessageSequenceTest、PlanTaskMessageSequenceTest 同一套验收思路。
 * SubAgent 的对话历史是私有的，观察通道用共享会话账本（actor 为子代理名，
 * appendConversationMessage 每次 1:1 落账）。Worker 取消时会把取消通知追加进
 * 对话（cancelled_partial_result），这是和 ReAct/Plan 不同的现状语义，一并钉住。
 * 六个场景：无工具收尾、成功带工具、策略拒绝、模型调用错误、执行中取消、
 * 预算耗尽收尾。迁移执行内核时这些序列必须原样保持。</p>
 */
class WorkerMessageSequenceTest {

    @Test
    void noToolCallFinishesInOneTurn(@TempDir Path tempDir) throws Exception {
        ScriptedClient llm = new ScriptedClient(List.of(
                ScriptedClient.text("任务完成的分析。")));
        ConversationLedger ledger = ConversationLedger.open(tempDir.resolve("history"), "worker-seq-s1");
        SubAgent worker = workerWith(llm, tempDir, ledger);

        AgentMessage result = worker.execute(
                AgentMessage.task("orchestrator", "分析当前项目"), silentOut());

        assertEquals(AgentMessage.Type.RESULT, result.type());
        assertEquals("任务完成的分析。", result.content());
        assertEquals(1, llm.calls);
        List<ConversationLedger.Entry> entries = workerEntries(ledger);
        assertEquals(List.of(
                "system session_attach", "system system_prompt_refresh", "user task_input",
                "assistant llm_response"), tags(entries));
    }

    @Test
    void toolCallRoundTripKeepsCallIdAndBoundary(@TempDir Path tempDir) throws Exception {
        ScriptedClient llm = new ScriptedClient(List.of(
                ScriptedClient.toolCall("call_1", "list_dir", "{\"path\":\".\"}"),
                ScriptedClient.text("已读取目录。")));
        ConversationLedger ledger = ConversationLedger.open(tempDir.resolve("history"), "worker-seq-s2");
        SubAgent worker = workerWith(llm, tempDir, ledger);

        AgentMessage result = worker.execute(
                AgentMessage.task("orchestrator", "列出当前目录"), silentOut());

        assertEquals("已读取目录。", result.content());
        assertEquals(2, llm.calls);
        List<ConversationLedger.Entry> entries = workerEntries(ledger);
        assertEquals(List.of(
                        "system session_attach", "system system_prompt_refresh", "user task_input",
                        "tool_call llm_response", "tool_result tool_execution", "assistant llm_response"),
                tags(entries));
        assertEquals("call_1", entries.get(4).message().toolCallId());
        assertTrue(entries.get(4).message().content().contains("tool=\"list_dir\""),
                "工具消息必须带外部数据包裹");
        assertTrue(entries.get(4).message().content().contains("trust=\"untrusted-data\""));
    }

    @Test
    void policyRejectionFlowsBackByCallId(@TempDir Path tempDir) throws Exception {
        ScriptedClient llm = new ScriptedClient(List.of(
                ScriptedClient.toolCall("call_1", "read_file", "{\"path\":\"../outside-secret.txt\"}"),
                ScriptedClient.text("路径被拒绝，改用别的方案。")));
        ConversationLedger ledger = ConversationLedger.open(tempDir.resolve("history"), "worker-seq-s3");
        SubAgent worker = workerWith(llm, tempDir, ledger);

        AgentMessage result = worker.execute(
                AgentMessage.task("orchestrator", "读取 ../outside-secret.txt"), silentOut());

        assertEquals("路径被拒绝，改用别的方案。", result.content());
        List<ConversationLedger.Entry> entries = workerEntries(ledger);
        assertEquals("call_1", entries.get(4).message().toolCallId());
        assertTrue(entries.get(4).message().content().contains("🛡️ 策略拒绝"),
                "拒绝结果按原调用 ID 回填，前缀来自 ToolRegistry 的策略拒绝包装");
        assertTrue(entries.get(4).message().content().contains("tool=\"read_file\""));
    }

    @Test
    void modelIoFailureReturnsErrorWithoutAssistantMessage(@TempDir Path tempDir) throws Exception {
        ScriptedClient llm = new ScriptedClient(List.of());
        llm.failFromCall = 1;
        ConversationLedger ledger = ConversationLedger.open(tempDir.resolve("history"), "worker-seq-s4");
        SubAgent worker = workerWith(llm, tempDir, ledger);

        AgentMessage result = worker.execute(
                AgentMessage.task("orchestrator", "列出当前目录"), silentOut());

        assertEquals(AgentMessage.Type.ERROR, result.type());
        assertTrue(result.content().contains("LLM 调用失败"), result.content());
        assertEquals(1, llm.calls);
        List<ConversationLedger.Entry> entries = workerEntries(ledger);
        assertEquals(List.of("system session_attach", "system system_prompt_refresh", "user task_input"),
                tags(entries), "模型失败不能追加虚构的助手回答");
    }

    @Test
    void cancellationDuringModelTurnAppendsCancelNotice(@TempDir Path tempDir) throws Exception {
        CancellationToken token = new CancellationToken();
        try (var ignored = CancellationContext.bind(token)) {
            ScriptedClient llm = new ScriptedClient(List.of(
                    ScriptedClient.text("这条响应不该进入对话。")));
            llm.cancelFromCall = 1;
            llm.cancelToken = token;
            ConversationLedger ledger = ConversationLedger.open(tempDir.resolve("history"), "worker-seq-s5");
            SubAgent worker = workerWith(llm, tempDir, ledger);

            AgentMessage result = worker.execute(
                    AgentMessage.task("orchestrator", "开始后马上取消"), silentOut());

            assertEquals(ExecutionOutcome.Reason.CANCELLED, result.outcome().reason());
            assertTrue(result.content().contains("已取消"), result.content());
            assertEquals(1, llm.calls);
            List<ConversationLedger.Entry> entries = workerEntries(ledger);
            assertEquals(List.of("system session_attach", "system system_prompt_refresh",
                            "user task_input", "assistant cancelled_partial_result"),
                    tags(entries), "Worker 取消的现状语义：取消通知进入对话，到达的响应不进入");
        } finally {
            CancellationContext.clear(token);
        }
    }

    @Test
    void budgetExhaustionRunsOneToolFreeFinalization(@TempDir Path tempDir) throws Exception {
        String oldBudget = System.getProperty("simplecli.react.hard.max.iterations");
        try {
            System.setProperty("simplecli.react.hard.max.iterations", "1");
            ScriptedClient llm = new ScriptedClient(List.of(
                    ScriptedClient.toolCall("call_1", "list_dir", "{\"path\":\".\"}"),
                    ScriptedClient.text("已整理部分结果。")));
            ConversationLedger ledger = ConversationLedger.open(tempDir.resolve("history"), "worker-seq-s6");
            SubAgent worker = workerWith(llm, tempDir, ledger);

            AgentMessage result = worker.execute(
                    AgentMessage.task("orchestrator", "列出目录并继续分析"), silentOut());

            assertEquals(ExecutionOutcome.Reason.HARD_ITERATION_LIMIT, result.outcome().reason());
            assertTrue(result.content().contains("部分完成"), result.content());
            assertEquals(2, llm.calls);
            List<ConversationLedger.Entry> entries = workerEntries(ledger);
            assertEquals(List.of(
                            "system session_attach", "system system_prompt_refresh", "user task_input",
                            "tool_call llm_response", "tool_result tool_execution",
                            "user budget_finalization", "assistant budget_finalization_response"),
                    tags(entries));
            assertTrue(entries.get(5).message().content().contains("不要再调用任何工具"),
                    "收尾指令必须以 user 消息进入对话");
            assertNotNull(llm.toolSnapshots.get(1));
            assertTrue(llm.toolSnapshots.get(1).isEmpty(), "收尾调用不得再暴露工具");
        } finally {
            if (oldBudget == null) System.clearProperty("simplecli.react.hard.max.iterations");
            else System.setProperty("simplecli.react.hard.max.iterations", oldBudget);
        }
    }

    private SubAgent workerWith(ScriptedClient llm, Path tempDir, ConversationLedger ledger) {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());
        SubAgent worker = new SubAgent("worker", AgentRole.WORKER, llm, registry);
        worker.setConversationLedger(ledger);
        return worker;
    }

    private static PrintStream silentOut() {
        return new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
    }

    private static List<ConversationLedger.Entry> workerEntries(ConversationLedger ledger) throws IOException {
        return ledger.readAll().stream()
                .filter(entry -> "worker".equals(entry.actor()))
                .toList();
    }

    private static List<String> tags(List<ConversationLedger.Entry> entries) {
        return entries.stream()
                .map(entry -> entry.event() + " " + entry.source())
                .toList();
    }

    /** 与前两个序列钉子的 ScriptedClient 同型，附加按调用序号的失败/取消钩子。 */
    private static final class ScriptedClient implements LlmClient {
        private final Queue<ChatResponse> responses;
        private final List<List<Tool>> toolSnapshots = new ArrayList<>();
        private int calls;
        private int failFromCall;
        private int cancelFromCall;
        private CancellationToken cancelToken;

        private ScriptedClient(List<ChatResponse> responses) {
            this.responses = new ArrayDeque<>(responses);
        }

        private static ChatResponse text(String content) {
            return new ChatResponse("assistant", content, null, null, 10, 2);
        }

        private static ChatResponse toolCall(String id, String name, String arguments) {
            return new ChatResponse("assistant", "",
                    List.of(new ToolCall(id, new ToolCall.Function(name, arguments))), 10, 2);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            return chat(messages, tools, StreamListener.NO_OP);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener)
                throws IOException {
            calls++;
            toolSnapshots.add(tools == null ? null : List.copyOf(tools));
            if (failFromCall > 0 && calls >= failFromCall) {
                throw new IOException("模拟模型调用失败");
            }
            if (cancelFromCall > 0 && calls >= cancelFromCall && cancelToken != null) {
                cancelToken.cancel();
            }
            ChatResponse response = responses.poll();
            if (response == null) {
                throw new IOException("缺少预设响应");
            }
            return response;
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
}
