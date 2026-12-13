package com.simplecli.agent;

import com.simplecli.ai.runtime.CancellationContext;
import com.simplecli.ai.runtime.CancellationToken;
import com.simplecli.history.ConversationLedger;
import com.simplecli.llm.LlmClient;
import com.simplecli.memory.MemoryManager;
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
 * Plan 单任务六个场景的固定消息序列基线（阶段 4 迁移前钉住现状）。
 *
 * <p>与 ReactMessageSequenceTest 同一套验收思路；Plan 任务的消息列表是私有的，
 * 观察通道改用共享会话账本：executeTaskWithPolicy 每次追加任务消息都会 1:1 落账，
 * actor 固定为 "task:task_1"（Planner 解析计划时会把任务重编号）。把每个场景的
 * (event, source) 序列、工具调用 ID、包裹标记与模型调用数硬编码下来：无工具收尾、
 * 成功带工具、策略拒绝、模型调用错误、执行中取消、预算耗尽收尾。迁移执行内核时
 * 这些序列必须原样保持。</p>
 */
class PlanTaskMessageSequenceTest {

    @Test
    void noToolCallFinishesWithPlannerAndOneTaskTurn(@TempDir Path tempDir) throws Exception {
        ScriptedClient llm = new ScriptedClient(List.of(
                planJson(),
                ScriptedClient.text("目录读取完成")));
        ConversationLedger ledger = ConversationLedger.open(tempDir.resolve("history"), "plan-seq-s1");
        PlanExecuteAgent agent = agentWith(llm, tempDir, ledger);

        String result = agent.run("列出当前目录");

        assertTrue(result.contains("计划执行完成"), result);
        assertEquals(2, llm.calls, "规划一次 + 任务一次");
        assertEquals(List.of("system system_prompt", "user task_input", "assistant llm_response"),
                tags(taskEntries(ledger)));
    }

    @Test
    void toolCallRoundTripKeepsCallIdAndBoundary(@TempDir Path tempDir) throws Exception {
        ScriptedClient llm = new ScriptedClient(List.of(
                planJson(),
                ScriptedClient.toolCall("call_1", "list_dir", "{\"path\":\".\"}"),
                ScriptedClient.text("已读取目录。")));
        ConversationLedger ledger = ConversationLedger.open(tempDir.resolve("history"), "plan-seq-s2");
        PlanExecuteAgent agent = agentWith(llm, tempDir, ledger);

        String result = agent.run("列出当前目录");

        assertTrue(result.contains("已读取目录"), result);
        assertEquals(3, llm.calls, "规划一次 + 任务两次");
        List<ConversationLedger.Entry> entries = taskEntries(ledger);
        assertEquals(List.of(
                        "system system_prompt", "user task_input",
                        "tool_call llm_response", "tool_result tool_execution", "assistant llm_response"),
                tags(entries));
        assertEquals("call_1", entries.get(3).message().toolCallId());
        assertTrue(entries.get(3).message().content().contains("tool=\"list_dir\""),
                "工具消息必须带外部数据包裹");
        assertTrue(entries.get(3).message().content().contains("trust=\"untrusted-data\""));
        assertEquals("已读取目录。", entries.get(4).message().content());
    }

    @Test
    void policyRejectionFlowsBackByCallId(@TempDir Path tempDir) throws Exception {
        ScriptedClient llm = new ScriptedClient(List.of(
                planJson(),
                ScriptedClient.toolCall("call_1", "read_file", "{\"path\":\"../outside-secret.txt\"}"),
                ScriptedClient.text("路径被拒绝，改用别的方案。")));
        ConversationLedger ledger = ConversationLedger.open(tempDir.resolve("history"), "plan-seq-s3");
        PlanExecuteAgent agent = agentWith(llm, tempDir, ledger);

        String result = agent.run("读取 ../outside-secret.txt");

        assertTrue(result.contains("路径被拒绝"), result);
        List<ConversationLedger.Entry> entries = taskEntries(ledger);
        assertEquals("call_1", entries.get(3).message().toolCallId());
        assertTrue(entries.get(3).message().content().contains("🛡️ 策略拒绝"),
                "拒绝结果按原调用 ID 回填，前缀来自 ToolRegistry 的策略拒绝包装");
        assertTrue(entries.get(3).message().content().contains("tool=\"read_file\""));
    }

    @Test
    void modelIoFailureMarksTaskFailedWithoutAssistantMessage(@TempDir Path tempDir) throws Exception {
        String oldReplans = System.getProperty("simplecli.plan.max.replans");
        try {
            System.setProperty("simplecli.plan.max.replans", "0");
            ScriptedClient llm = new ScriptedClient(List.of(planJson()));
            llm.failFromCall = 2;// 第二次调用是任务的模型轮
            ConversationLedger ledger = ConversationLedger.open(tempDir.resolve("history"), "plan-seq-s4");
            PlanExecuteAgent agent = agentWith(llm, tempDir, ledger);

            String result = agent.run("列出当前目录");

            assertTrue(result.contains("任务 task_1 失败"), result);
            assertTrue(result.contains("模拟模型调用失败"), result);
            assertEquals(2, llm.calls);
            List<ConversationLedger.Entry> entries = taskEntries(ledger);
            assertEquals(List.of("system system_prompt", "user task_input"), tags(entries),
                    "模型失败不能追加虚构的助手回答");
        } finally {
            if (oldReplans == null) System.clearProperty("simplecli.plan.max.replans");
            else System.setProperty("simplecli.plan.max.replans", oldReplans);
        }
    }

    @Test
    void cancellationDuringTaskModelTurnDropsTheResponse(@TempDir Path tempDir) throws Exception {
        CancellationToken token = CancellationContext.startRun();
        try (var ignored = CancellationContext.bind(token)) {
            ScriptedClient llm = new ScriptedClient(List.of(
                    planJson(),
                    ScriptedClient.text("这条响应不该进入任务消息。")));
            llm.cancelFromCall = 2;
            llm.cancelToken = token;
            ConversationLedger ledger = ConversationLedger.open(tempDir.resolve("history"), "plan-seq-s5");
            PlanExecuteAgent agent = agentWith(llm, tempDir, ledger);

            String result = agent.run("列出当前目录");

            assertTrue(result.contains("已取消"), result);
            assertEquals(2, llm.calls);
            assertEquals(List.of("system system_prompt", "user task_input"), tags(taskEntries(ledger)),
                    "取消后到达的响应不得进入任务消息");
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
                    planJson(),
                    ScriptedClient.toolCall("call_1", "list_dir", "{\"path\":\".\"}"),
                    ScriptedClient.text("已整理部分结果。")));
            ConversationLedger ledger = ConversationLedger.open(tempDir.resolve("history"), "plan-seq-s6");
            PlanExecuteAgent agent = agentWith(llm, tempDir, ledger);

            String result = agent.run("列出当前目录并继续分析");

            assertTrue(result.contains("部分完成"), result);
            assertEquals(3, llm.calls);
            List<ConversationLedger.Entry> entries = taskEntries(ledger);
            assertEquals(List.of(
                            "system system_prompt", "user task_input", "tool_call llm_response",
                            "tool_result tool_execution", "user budget_finalization",
                            "assistant budget_finalization_response"),
                    tags(entries));
            assertTrue(entries.get(4).message().content().contains("不要再调用任何工具"),
                    "收尾指令必须以 user 消息进入任务消息");
            assertNotNull(llm.toolSnapshots.get(2));
            assertTrue(llm.toolSnapshots.get(2).isEmpty(), "收尾调用不得再暴露工具");
            assertTrue(llm.messageSnapshots.get(2).stream()
                            .filter(message -> "user".equals(message.role()))
                            .map(LlmClient.Message::content)
                          .anyMatch(content -> content != null && content.contains("不要再调用任何工具")),
                    "收尾请求必须带上关闭工具的指令");
        } finally {
            if (oldBudget == null) System.clearProperty("simplecli.react.hard.max.iterations");
            else System.setProperty("simplecli.react.hard.max.iterations", oldBudget);
        }
    }

    private PlanExecuteAgent agentWith(ScriptedClient llm, Path tempDir, ConversationLedger ledger) {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());
        PrintStream out = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        PlanExecuteAgent agent = new PlanExecuteAgent(llm, registry, new MemoryManager(llm),
                (goal, plan) -> PlanExecuteAgent.PlanReviewDecision.execute(), out);
        agent.setConversationLedger(ledger);
        return agent;
    }

    private static List<ConversationLedger.Entry> taskEntries(ConversationLedger ledger) throws IOException {
        return ledger.readAll().stream()
                .filter(entry -> "task:task_1".equals(entry.actor()))
                .toList();
    }

    private static List<String> tags(List<ConversationLedger.Entry> entries) {
        return entries.stream()
                .map(entry -> entry.event() + " " + entry.source())
                .toList();
    }

    private static LlmClient.ChatResponse planJson() {
        return new LlmClient.ChatResponse("assistant", """
                {"summary":"列出当前目录","tasks":[
                  {"id":"t0","description":"列出当前目录并说明内容","type":"FILE_READ","dependencies":[]}
                ]}
                """, null, null, 10, 2);
    }

    /** 与 ReactMessageSequenceTest 的 ScriptedClient 同型，附加按调用序号的失败/取消钩子。 */
    private static final class ScriptedClient implements LlmClient {
        private final Queue<ChatResponse> responses;
        private final List<List<Message>> messageSnapshots = new ArrayList<>();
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
            messageSnapshots.add(List.copyOf(messages));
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
