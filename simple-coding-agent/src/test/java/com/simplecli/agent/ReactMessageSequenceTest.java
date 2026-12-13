package com.simplecli.agent;

import com.simplecli.ai.runtime.CancellationContext;
import com.simplecli.ai.runtime.CancellationToken;
import com.simplecli.hitl.ApprovalRequest;
import com.simplecli.hitl.ApprovalResult;
import com.simplecli.llm.LlmClient;
import com.simplecli.render.Renderer;
import com.simplecli.tool.ToolRegistry;
import com.simplecli.tui.StatusInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ReAct 六个场景的固定消息序列基线（阶段 4 迁移前钉住现状）。
 *
 * <p>计划书要求每次只替换一种执行模式、以固定消息序列比对。本测试把 conversationHistory
 * 的（角色、调用 ID、关键标记）序列硬编码下来：无工具收尾、成功带工具、策略拒绝、模型
 * 调用错误、执行中取消、预算耗尽收尾。迁移执行内核时这些序列必须原样保持。</p>
 */
class ReactMessageSequenceTest {

    @Test
    void noToolCallFinishesInOneTurn(@TempDir Path tempDir) {
        ScriptedClient llm = new ScriptedClient(List.of(
                ScriptedClient.text("分析完成：没有需要调用的工具。")));
        Agent agent = agentWith(llm, tempDir);

        String result = agent.run("你好");

        assertEquals("分析完成：没有需要调用的工具。", result);
        assertEquals(1, llm.calls, "单轮无工具只应请求一次");
        List<LlmClient.Message> history = agent.getConversationHistory();
        assertEquals(List.of("system", "user", "assistant"), roles(history));
        assertEquals("你好", history.get(1).content());
        assertEquals("分析完成：没有需要调用的工具。", history.get(2).content());
    }

    @Test
    void toolCallRoundTripKeepsCallIdAndBoundary(@TempDir Path tempDir) {
        ScriptedClient llm = new ScriptedClient(List.of(
                ScriptedClient.toolCall("call_1", "list_dir", "{\"path\":\".\"}"),
                ScriptedClient.text("已读取目录。")));
        Agent agent = agentWith(llm, tempDir);

        String result = agent.run("列出当前目录");

        assertEquals("已读取目录。", result);
        assertEquals(2, llm.calls);
        List<LlmClient.Message> history = agent.getConversationHistory();
        assertEquals(List.of("system", "user", "assistant", "tool", "assistant"), roles(history));
        assertEquals(List.of("call_1"), ids(history.get(2).toolCalls()));
        assertEquals("call_1", history.get(3).toolCallId());
        assertTrue(history.get(3).content().contains("tool=\"list_dir\""), "工具消息必须带外部数据包裹");
        assertTrue(history.get(3).content().contains("trust=\"untrusted-data\""));
        assertEquals("已读取目录。", history.get(4).content());
    }

    @Test
    void policyRejectionFlowsBackByCallId(@TempDir Path tempDir) {
        ScriptedClient llm = new ScriptedClient(List.of(
                ScriptedClient.toolCall("call_1", "read_file", "{\"path\":\"../outside-secret.txt\"}"),
                ScriptedClient.text("路径被拒绝，改用别的方案。")));
        Agent agent = agentWith(llm, tempDir);

        String result = agent.run("读取 ../outside-secret.txt");

        assertEquals("路径被拒绝，改用别的方案。", result);
        assertEquals(2, llm.calls);
        List<LlmClient.Message> history = agent.getConversationHistory();
        assertEquals(List.of("system", "user", "assistant", "tool", "assistant"), roles(history));
        assertEquals("call_1", history.get(3).toolCallId());
        assertTrue(history.get(3).content().contains("🛡️ 策略拒绝"),
                "拒绝结果按原调用 ID 回填，前缀来自 ToolRegistry 的策略拒绝包装");
        assertTrue(history.get(3).content().contains("tool=\"read_file\""));
    }

    @Test
    void modelIoFailureLeavesNoAssistantMessage(@TempDir Path tempDir) {
        ScriptedClient llm = new ScriptedClient(List.of());
        llm.failNext = true;
        Agent agent = agentWith(llm, tempDir);

        String result = agent.run("读取当前目录");

        assertTrue(result.contains("调用 LLM 失败"));
        assertEquals(1, llm.calls);
        List<LlmClient.Message> history = agent.getConversationHistory();
        assertEquals(List.of("system", "user"), roles(history),
                "模型失败不能追加虚构的助手回答");
    }

    @Test
    void cancellationDuringModelTurnDropsTheResponse(@TempDir Path tempDir) throws Exception {
        CancellationToken token = CancellationContext.startRun();
        try (var ignored = CancellationContext.bind(token)) {
            ScriptedClient llm = new ScriptedClient(List.of(
                    ScriptedClient.text("这条响应不该进入对话历史。")));
            llm.cancelDuringCall = token;
            Agent agent = agentWith(llm, tempDir);

            String result = agent.run("开始后马上取消");

            assertTrue(result.contains("已取消"), result);
            assertEquals(1, llm.calls);
            List<LlmClient.Message> history = agent.getConversationHistory();
            assertEquals(List.of("system", "user"), roles(history),
                    "取消后到达的响应不得进入对话历史");
        } finally {
            CancellationContext.clear(token);
        }
    }

    @Test
    void budgetExhaustionRunsOneToolFreeFinalization(@TempDir Path tempDir) {
        String old = System.getProperty("simplecli.react.hard.max.iterations");
        try {
            System.setProperty("simplecli.react.hard.max.iterations", "1");
            ScriptedClient llm = new ScriptedClient(List.of(
                    ScriptedClient.toolCall("call_1", "list_dir", "{\"path\":\".\"}"),
                    ScriptedClient.text("已整理部分结果。")));
            Agent agent = agentWith(llm, tempDir);

            String result = agent.run("列出目录并继续分析");

            assertTrue(result.contains("部分完成"), result);
            assertEquals(2, llm.calls);
            List<LlmClient.Message> history = agent.getConversationHistory();
            assertEquals(List.of("system", "user", "assistant", "tool", "user", "assistant"), roles(history));
            assertEquals("call_1", history.get(3).toolCallId());
            assertTrue(history.get(4).content().contains("不要再调用任何工具"), "收尾指令必须以 user 消息进入历史");
            assertTrue(llm.toolSnapshots.get(0) != null && !llm.toolSnapshots.get(0).isEmpty());
            assertNotNull(llm.toolSnapshots.get(1));
            assertTrue(llm.toolSnapshots.get(1).isEmpty(), "收尾调用不得再暴露工具");
        } finally {
            if (old == null) {
                System.clearProperty("simplecli.react.hard.max.iterations");
            } else {
                System.setProperty("simplecli.react.hard.max.iterations", old);
            }
        }
    }

    private Agent agentWith(ScriptedClient llm, Path tempDir) {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());
        Agent agent = new Agent(llm, registry);
        agent.setRenderer(new SilentRenderer());
        return agent;
    }

    private static List<String> roles(List<LlmClient.Message> history) {
        return history.stream().map(LlmClient.Message::role).toList();
    }

    private static List<String> ids(List<LlmClient.ToolCall> calls) {
        return calls.stream().map(LlmClient.ToolCall::id).toList();
    }

    /** 与 AgentBudgetFinalizationTest 相同的最小 LlmClient 假实现，附加取消与异常钩子。 */
    private static final class ScriptedClient implements LlmClient {
        private final Queue<ChatResponse> responses;
        private final List<List<Tool>> toolSnapshots = new ArrayList<>();
        private int calls;
        private boolean failNext;
        private CancellationToken cancelDuringCall;

        private ScriptedClient(List<ChatResponse> responses) {
            this.responses = new ArrayDeque<>(responses);
        }

        private static ChatResponse text(String content) {
            return new ChatResponse("assistant", content, null, 10, 2);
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
            if (failNext) {
                throw new IOException("模拟模型调用失败");
            }
            if (cancelDuringCall != null) {
                cancelDuringCall.cancel();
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

    /** 只实现 Renderer 的抽象方法并保持安静，与 AgentBudgetFinalizationTest 的 StatusRenderer 同型。 */
    private static final class SilentRenderer implements Renderer {
        private final PrintStream output = new PrintStream(new ByteArrayOutputStream());

        @Override public void start() {}
        @Override public void close() { output.close(); }
        @Override public PrintStream stream() { return output; }
        @Override public void appendToolCalls(List<LlmClient.ToolCall> toolCalls) {}
        @Override public void appendDiff(String filePath, String before, String after) {}
        @Override public void updateStatus(StatusInfo status) {}
        @Override public ApprovalResult promptApproval(ApprovalRequest request) {
            return ApprovalResult.reject("test");
        }
        @Override public int openPalette(String title, List<String> items) { return -1; }
    }
}
