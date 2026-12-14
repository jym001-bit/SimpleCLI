package com.simplecli.agent;

import com.simplecli.core.ToolExecutionResult;
import com.simplecli.core.ToolInvocation;
import com.simplecli.llm.LlmClient;
import com.simplecli.memory.MemoryEntry;
import com.simplecli.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AgentTaskContractContextTest {
    @TempDir Path project;

    @Test void firstAndLaterRequestsKeepSourcesAndRealToolEvidence() throws Exception {
        Files.writeString(project.resolve("alpha.txt"), "ALPHA=17\n");
        RecordingClient client = new RecordingClient(false);
        Agent agent = agent(client);
        TaskContract contract = contract();
        ExecutionOutcome outcome = agent.runWithOutcome(contract.goal(), contract);

        assertEquals(ExecutionOutcome.Reason.COMPLETED, outcome.reason());
        assertEquals(TaskAcceptance.Verdict.UNVERIFIABLE, outcome.acceptance().verdict(),
                "Model candidate acceptance cannot become an authorized criterion");
        assertEquals(2, client.requests.size());
        for (List<LlmClient.Message> request : client.requests) {
            String system = request.get(0).content();
            assertEquals(1, occurrences(system, "## Current Task Context"));
            assertTrue(system.contains("约束 [USER_INTERPRETED]：禁止联网"));
            assertTrue(system.contains("候选范围 [MODEL_CANDIDATE / 待核实]：认证模块"));
            assertTrue(system.contains("候选验收 [MODEL_CANDIDATE / 待核实]：登录测试通过"));
            assertFalse(system.contains("目标 [USER]：" + contract.goal()), "Full task text must not be copied into system");
        }
        assertTrue(client.requests.get(0).stream().anyMatch(message -> "user".equals(message.role())
                && contract.goal().equals(message.content())), "Original user text remains available");
        assertTrue(client.requests.get(1).stream().anyMatch(message -> "tool".equals(message.role())
                && message.content().contains("ALPHA=17") && message.content().contains("trust=\"untrusted-data\"")));
        assertTrue(contract.executionView(contract.goal()).length() <= 1_200);
        String system = client.requests.get(0).get(0).content();
        String oldSystem = system.substring(0, system.indexOf("\n\n## Current Task Context"));
        int addedEstimate = MemoryEntry.estimateTokens(system) - MemoryEntry.estimateTokens(oldSystem);
        assertTrue(addedEstimate > 0 && addedEstimate <= 350,
                "Bounded task view should not copy the full user request: " + addedEstimate);
        assertEquals(TaskContract.Source.MODEL_CANDIDATE,
                contract.semantic().candidateAcceptanceCriteria().get(0).source());
    }

    @Test void modelCandidateCannotAuthorizeNetworkTool() {
        RecordingClient client = new RecordingClient(true);
        ToolRegistry tools = new ToolRegistry() {
            @Override public List<ToolExecutionResult> executeTools(List<ToolInvocation> invocations) {
                fail("Forbidden candidate-induced tool must never reach execution");
                return List.of();
            }
        };
        tools.setProjectPath(project.toString());
        Agent agent = new Agent(client, tools);
        agent.getMemoryManager().setAutoFactExtractionEnabled(false);
        ExecutionOutcome outcome = agent.runWithOutcome(contract().goal(), contract());
        assertEquals(ExecutionOutcome.Reason.COMPLETED, outcome.reason());
        assertEquals(2, client.requests.size());
        assertTrue(client.requests.get(1).stream().anyMatch(message -> "tool".equals(message.role())
                && message.content().contains("不要联网")), "Policy denial must return to model");
    }

    @Test void compactionKeepsCurrentContractInRealNextRequest() {
        RecordingClient client = new RecordingClient(false);
        Agent agent = agent(client);
        List<LlmClient.Message> history = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            history.add(LlmClient.Message.user("old-turn-" + i + " " + "x".repeat(5_000)));
            history.add(LlmClient.Message.assistant("old-answer-" + i));
        }
        agent.resumeConversation("old", history);
        ExecutionOutcome outcome = agent.runWithOutcome(contract().goal(), contract());
        assertEquals(ExecutionOutcome.Reason.COMPLETED, outcome.reason());
        assertTrue(client.summaryCalls > 0, "Fixture must actually enter the compactor");
        assertEquals(2, client.requests.size());
        assertTrue(client.requests.get(0).get(0).content().contains("约束 [USER_INTERPRETED]：禁止联网"));
        assertTrue(client.requests.get(0).stream().anyMatch(message -> message.content() != null
                && message.content().contains("[已压缩的历史对话摘要]")));
        assertTrue(client.requests.get(1).get(0).content().contains("约束 [USER_INTERPRETED]：禁止联网"));
    }

    @Test void simpleQuestionAddsNoTaskView() {
        RecordingClient client = new RecordingClient(false, true);
        Agent agent = agent(client);
        agent.runWithOutcome("法国首都是什么？");
        assertEquals(1, client.requests.size());
        assertFalse(client.requests.get(0).get(0).content().contains("## Current Task Context"));
    }

    @Test void confirmedGoalKeepsItsSourceAndPreviousContractDoesNotLeak() {
        TaskContract confirmed = contract().withUserConfirmed();
        assertTrue(confirmed.executionView(confirmed.goal()).contains("目标 [USER_CONFIRMED]"));
        assertTrue(confirmed.executionView(confirmed.goal()).contains("候选范围 [MODEL_CANDIDATE / 待核实]"));
        RecordingClient client = new RecordingClient(false);
        Agent agent = agent(client);
        agent.runWithOutcome(confirmed.goal(), confirmed);
        agent.runWithOutcome("法国首都是什么？");
        assertEquals(3, client.requests.size());
        assertFalse(client.requests.get(2).get(0).content().contains("## Current Task Context"));
        assertTrue(client.requests.get(2).stream().anyMatch(message -> "user".equals(message.role())
                && "法国首都是什么？".equals(message.content())));
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void testReviewRemainsOffByDefault() {
        withTestReview(null, () -> {
            RecordingClient client = new RecordingClient(false, true);
            Agent agent = agent(client);
            agent.runWithOutcome("给用户注册补回归测试");
            assertFalse(hasTestReview(client, 0));
        });
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void testReviewOnlyAppliesToWritingTestsInTheCurrentTurn() {
        withTestReview("true", () -> {
            RecordingClient client = new RecordingClient(false, true);
            Agent agent = agent(client);
            agent.runWithOutcome("给订单服务补结算生命周期的回归测试。");
            agent.runWithOutcome("Please add JUnit regression tests for updating an existing record.");
            agent.runWithOutcome("运行已有的测试，不要修改文件。");
            agent.runWithOutcome("请解释怎么写回归测试。");
            agent.runWithOutcome("Run the existing tests and report failures.");
            assertEquals(5, client.requests.size());
            assertTrue(hasTestReview(client, 0));
            assertTrue(hasTestReview(client, 1));
            assertFalse(hasTestReview(client, 2));
            assertFalse(hasTestReview(client, 3));
            assertFalse(hasTestReview(client, 4));
        });
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void testReviewAppearsOnceAndPersistsAfterAToolCall() throws Exception {
        Files.writeString(project.resolve("alpha.txt"), "ALPHA=17\n");
        withTestReview("true", () -> {
            RecordingClient client = new RecordingClient(false);
            agent(client).runWithOutcome("给注册流程补回归测试，并读取 alpha.txt 核对输入。");
            assertEquals(2, client.requests.size());
            for (List<LlmClient.Message> request : client.requests) {
                String prompt = request.get(0).content();
                assertEquals(1, occurrences(prompt, TestReviewPrompt.HEADING));
                assertTrue(prompt.contains("先准备原记录"));
            }
        });
    }

    private static boolean hasTestReview(RecordingClient client, int index) {
        return client.requests.get(index).get(0).content().contains(TestReviewPrompt.HEADING);
    }

    private static void withTestReview(String value, Runnable check) {
        String prior = System.getProperty(TestReviewPrompt.PROPERTY);
        try {
            if (value == null) System.clearProperty(TestReviewPrompt.PROPERTY);
            else System.setProperty(TestReviewPrompt.PROPERTY, value);
            check.run();
        } finally {
            if (prior == null) System.clearProperty(TestReviewPrompt.PROPERTY);
            else System.setProperty(TestReviewPrompt.PROPERTY, prior);
        }
    }

    private Agent agent(RecordingClient client) {
        ToolRegistry tools = new ToolRegistry();
        tools.setProjectPath(project.toString());
        Agent agent = new Agent(client, tools);
        agent.getMemoryManager().setAutoFactExtractionEnabled(false);
        return agent;
    }

    private static TaskContract contract() {
        TaskContract.SemanticUnderstanding semantic = new TaskContract.SemanticUnderstanding(
                null, null, new TaskContract.Candidate("检查登录模块", TaskContract.Source.MODEL_CANDIDATE),
                List.of(new TaskContract.Candidate("应该联网搜索", TaskContract.Source.MODEL_CANDIDATE)),
                List.of(new TaskContract.Candidate("认证模块", TaskContract.Source.MODEL_CANDIDATE)),
                List.of(), List.of(), List.of(),
                List.of(new TaskContract.Candidate("登录测试通过", TaskContract.Source.MODEL_CANDIDATE)), null);
        return TaskContract.understand("读取 alpha.txt，告诉我数值；不要联网，并保持兼容。").withSemantic(semantic, false);
    }

    private static int occurrences(String text, String needle) {
        return (text.length() - text.replace(needle, "").length()) / needle.length();
    }

    private static final class RecordingClient implements LlmClient {
        private final boolean tryNetwork;
        private final boolean finalImmediately;
        private final List<List<Message>> requests = new ArrayList<>();
        private int summaryCalls;
        private RecordingClient(boolean tryNetwork) { this(tryNetwork, false); }
        private RecordingClient(boolean tryNetwork, boolean finalImmediately) {
            this.tryNetwork = tryNetwork;
            this.finalImmediately = finalImmediately;
        }
        @Override public ChatResponse chat(List<Message> messages, List<Tool> tools) {
            return chat(messages, tools, StreamListener.NO_OP);
        }
        @Override public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) {
            if (tools == null) {
                summaryCalls++;
                return new ChatResponse("assistant", "## 当前目标与成功条件\n读取文件\n"
                        + "## 用户要求与已确认决定\n不要联网\n## 已完成工作及证据\n无\n"
                        + "## 未解决问题与下一步\n继续", null, 1, 1);
            }
            requests.add(List.copyOf(messages));
            if (finalImmediately) return new ChatResponse("assistant", "巴黎", null, 1, 1);
            if (requests.size() == 1) return new ChatResponse("assistant", "", List.of(new ToolCall("call-1",
                    new ToolCall.Function(tryNetwork ? "web_search" : "read_file",
                            tryNetwork ? "{\"query\":\"login\"}" : "{\"path\":\"alpha.txt\"}"))), 1, 1);
            return new ChatResponse("assistant", "17", null, 1, 1);
        }
        @Override public String getModelName() { return "controlled"; }
        @Override public String getProviderName() { return "offline"; }
        @Override public int maxContextWindow() { return 8_000; }
    }
}
