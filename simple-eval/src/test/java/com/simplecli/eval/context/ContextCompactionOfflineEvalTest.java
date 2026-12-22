package com.simplecli.eval.context;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.simplecli.agent.Agent;
import com.simplecli.agent.ExecutionOutcome;
import com.simplecli.context.CompactionSettings;
import com.simplecli.core.ToolExecutionResult;
import com.simplecli.core.ToolInvocation;
import com.simplecli.history.ConversationLedger;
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
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 上下文压缩与溢出恢复的离线确定性评测（simple-eval 模块内运行）。
 *
 * <p><b>这不是真实模型评测：</b>所有控制流都使用测试内的 FakeLlmClient、确定性 Token 估算和
 * 脚本化响应，不访问网络、不读取 API Key、不产生模型费用。它只衡量压缩/恢复机制本身的可观测
 * 指标，用来在离线 CI 中防回归，不能当作真实模型上的效果或正式榜单结论。</p>
 *
 * <p>输出指标：压缩前后 Token、压缩率（after/before）、摘要调用次数、恢复尝试次数与成功率、
 * 重复工具执行次数、工具协议完整性和关键事实保留。</p>
 */
class ContextCompactionOfflineEvalTest {

    private static final CompactionSettings SETTINGS =
            new CompactionSettings(true, true, 16_384, 40);
    private static final Pattern FACT_PATTERN = Pattern.compile("FACT-[A-Za-z0-9-]+");
    private static final String SUMMARY_SYSTEM_MARKER = "对话摘要助手";

    @TempDir
    Path tempDir;

    @Test
    void runsDeterministicOfflineScenariosAndReportsMetrics() throws Exception {
        List<Map<String, Object>> scenarios = new ArrayList<>();

        scenarios.add(runThresholdScenario(tempDir.resolve("threshold")));
        scenarios.add(runSingleTurnScenario(tempDir.resolve("single-turn")));
        scenarios.add(runOverflowScenario(tempDir.resolve("overflow-success"), false, true));
        scenarios.add(runOverflowScenario(tempDir.resolve("truncated-success"), true, true));
        scenarios.add(runOverflowScenario(tempDir.resolve("double-overflow"), false, false));

        int recoveryAttempts = 0;
        int recoverySuccesses = 0;
        int duplicateToolExecutions = 0;
        int protocolValid = 0;
        int factsRetained = 0;
        int summaryCallsTotal = 0;
        long totalBefore = 0;
        long totalAfter = 0;
        for (Map<String, Object> scenario : scenarios) {
            totalBefore += ((Number) scenario.get("tokens_before")).longValue();
            totalAfter += ((Number) scenario.get("tokens_after")).longValue();
            summaryCallsTotal += ((Number) scenario.get("summary_calls")).intValue();
            duplicateToolExecutions += ((Number) scenario.get("duplicate_tool_executions")).intValue();
            if (Boolean.TRUE.equals(scenario.get("protocol_valid"))) {
                protocolValid++;
            }
            if (Boolean.TRUE.equals(scenario.get("key_facts_retained"))) {
                factsRetained++;
            }
            Object attempts = scenario.get("recovery_attempts");
            if (attempts instanceof Number number && number.intValue() > 0) {
                recoveryAttempts += number.intValue();
                if (Boolean.TRUE.equals(scenario.get("recovery_success"))) {
                    recoverySuccesses++;
                }
            }
        }
        double recoveryRate = recoveryAttempts == 0
                ? 0.0d
                : (double) recoverySuccesses / recoveryAttempts;
        double aggregateRatio = totalBefore == 0 ? 0.0d : (double) totalAfter / totalBefore;

        Map<String, Object> aggregate = new LinkedHashMap<>();
        aggregate.put("scenarios", scenarios.size());
        aggregate.put("tokens_before_total", totalBefore);
        aggregate.put("tokens_after_total", totalAfter);
        aggregate.put("compression_ratio", round4(aggregateRatio));
        aggregate.put("reduction_percent", round1((1.0d - aggregateRatio) * 100.0d));
        aggregate.put("summary_calls_total", summaryCallsTotal);
        aggregate.put("recovery_attempts", recoveryAttempts);
        aggregate.put("recovery_successes", recoverySuccesses);
        aggregate.put("recovery_success_rate", round4(recoveryRate));
        aggregate.put("duplicate_tool_executions", duplicateToolExecutions);
        aggregate.put("protocol_integrity", protocolValid + "/" + scenarios.size());
        aggregate.put("key_fact_retention", factsRetained + "/" + scenarios.size());

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("mode", "offline_deterministic_simulation_not_real_model");
        report.put("note", "FakeLlmClient + deterministic token estimate; no network, API key, "
                + "real provider call or cost");
        report.put("scenarios", scenarios);
        report.put("aggregate", aggregate);

        String json = new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(report);
        Path reportFile = Path.of("target", "context-compaction-offline-eval.json");
        Files.createDirectories(reportFile.getParent());
        Files.writeString(reportFile, json + System.lineSeparator(), StandardCharsets.UTF_8);
        System.out.println("[offline-eval] " + json);

        assertTrue(totalAfter < totalBefore, "压缩后总 Token 应下降");
        assertEquals(0, duplicateToolExecutions, "恢复路径不能重复执行工具");
        assertEquals(scenarios.size(), protocolValid, "所有场景恢复后的工具协议完整");
        assertEquals(scenarios.size(), factsRetained, "所有场景关键事实应保留在最终上下文");
        assertEquals(2, recoverySuccesses);
        assertEquals(3, recoveryAttempts);
        assertEquals(2.0d / 3.0d, recoveryRate, 0.0001d);
        assertEquals(5, summaryCallsTotal);
    }

    private Map<String, Object> runThresholdScenario(Path project) throws Exception {
        ScenarioEnv env = env(project, "threshold-sim", 16_000);
        env.agent.resumeConversation("threshold-seed", List.of(
                LlmClient.Message.user("prior work FACT-OLD-001 " + "p".repeat(50_000)),
                LlmClient.Message.assistant("prior answer one"),
                LlmClient.Message.user("recent question FACT-RECENT-002 " + "r".repeat(300)),
                LlmClient.Message.assistant("recent answer")));
        env.registry.resultText = "TOOL_OUTPUT FACT-TOOL-003 " + "x".repeat(1_200);
        env.client.normal(toolCallResponse("call-threshold", "read_file", "{\"path\":\"big.txt\"}"));
        env.client.normal(textResponse("threshold final answer"));

        ExecutionOutcome outcome = env.agent.runWithOutcome("now inspect file");

        List<LlmClient.Message> history = env.agent.getConversationHistory();
        Map<String, Object> metrics = metrics(
                "threshold_compaction_preserve_recent", env, history,
                outcome.reason() == ExecutionOutcome.Reason.COMPLETED,
                List.of("FACT-OLD-001", "FACT-RECENT-002", "FACT-TOOL-003"));
        assertEquals(ExecutionOutcome.Reason.COMPLETED, outcome.reason(), outcome.content());
        assertEquals(1, env.registry.executions.size());
        assertEquals(0, env.registry.duplicateExecutions());
        assertEquals(1, env.client.summaryCalls);
        assertEquals("full_summary", metrics.get("strategy"));
        assertEquals(0, ((Number) metrics.get("recovery_attempts")).intValue());
        assertTrue(((Number) metrics.get("tokens_after")).longValue()
                < ((Number) metrics.get("tokens_before")).longValue());
        assertEquals(1, history.stream()
                .filter(message -> "threshold final answer".equals(message.content())).count());
        return metrics;
    }

    /**
     * 单轮超长任务：一个用户任务内先调用工具，工具返回后达到阈值。
     * 轮次内部找不到用户边界时切在 assistant(tool_call) 前，只生成本轮前半段前缀摘要，
     * 最近的工具调用与结果原样保留，验证 split turn 只调用一次摘要模型。
     */
    private Map<String, Object> runSingleTurnScenario(Path project) throws Exception {
        ScenarioEnv env = env(project, "single-turn-sim", 16_000);
        env.registry.resultText = "TOOL_OUTPUT FACT-SINGLE-TOOL-010 " + "t".repeat(12_000);
        env.client.normal(toolCallResponse("call-single", "read_file", "{\"path\":\"long.txt\"}"));
        env.client.normal(textResponse("single-turn final answer"));

        String request = "single turn long request FACT-SINGLE-REQ-010 " + "q".repeat(40_000);
        ExecutionOutcome outcome = env.agent.runWithOutcome(request);

        List<LlmClient.Message> history = env.agent.getConversationHistory();
        Map<String, Object> metrics = metrics(
                "single_turn_long_task", env, history,
                outcome.reason() == ExecutionOutcome.Reason.COMPLETED,
                List.of("FACT-SINGLE-REQ-010", "FACT-SINGLE-TOOL-010"));
        assertEquals(ExecutionOutcome.Reason.COMPLETED, outcome.reason(), outcome.content());
        assertEquals(1, env.registry.executions.size());
        assertEquals(0, env.registry.duplicateExecutions());
        assertEquals(1, env.client.summaryCalls, "单轮 split turn 只生成本轮前缀摘要，不额外生成历史摘要");
        assertEquals("turn_prefix_summary", metrics.get("strategy"));
        assertTrue(((Number) metrics.get("tokens_before")).longValue()
                > ((Number) metrics.get("tokens_after")).longValue());
        assertEquals(1, history.stream()
                .filter(message -> "single-turn final answer".equals(message.content())).count());
        return metrics;
    }

    private Map<String, Object> runOverflowScenario(Path project, boolean truncated, boolean secondSucceeds)
            throws Exception {
        String name = truncated ? "truncated_recovery_success"
                : secondSucceeds ? "overflow_recovery_success" : "overflow_retry_failure";
        ScenarioEnv env = env(project, name, 128_000);
        String seedFact = truncated ? "FACT-SEED-006" : secondSucceeds ? "FACT-SEED-004" : "FACT-SEED-008";
        String toolFact = truncated ? "FACT-TOOL-007" : secondSucceeds ? "FACT-TOOL-005" : "FACT-TOOL-009";
        env.registry.resultText = "TOOL_OUTPUT " + toolFact + " " + "x".repeat(1_200);

        // 第一轮：真实执行一次工具并完成回答，作为后续恢复不能重复执行工具的基线。
        env.client.normal(toolCallResponse("call-seed", "write_file",
                "{\"path\":\"seed.txt\",\"content\":\"seed side effect\"}"));
        env.client.normal(textResponse("seed answer"));
        ExecutionOutcome seed = env.agent.runWithOutcome("seed question " + seedFact + " " + "q".repeat(500));
        assertEquals(ExecutionOutcome.Reason.COMPLETED, seed.reason(), seed.content());
        assertEquals(1, env.registry.executions.size());

        // 第二轮：触发溢出/截断，走压缩恢复。
        if (truncated) {
            env.client.normal(truncatedResponse("TRUNCATED_PARTIAL"));
            if (secondSucceeds) {
                env.client.normal(textResponse("recovered after truncation"));
            }
        } else if (secondSucceeds) {
            env.client.failure(new IOException("maximum context length exceeded"));
            env.client.normal(textResponse("recovered answer"));
        } else {
            env.client.failure(new IOException("maximum context length exceeded"));
            env.client.failure(new IOException("context_length_exceeded on retry"));
        }

        ExecutionOutcome outcome = env.agent.runWithOutcome("second question");
        List<LlmClient.Message> history = env.agent.getConversationHistory();
        Map<String, Object> metrics = metrics(
                name, env, history, outcome.reason() == ExecutionOutcome.Reason.COMPLETED,
                List.of(seedFact, toolFact));

        assertEquals(1, env.registry.executions.size(), "恢复不能重复执行已完成的工具");
        assertEquals(0, env.registry.duplicateExecutions());
        assertEquals(1, env.client.summaryCalls, "每个独立恢复最多压缩一次");
        assertEquals(1, ((Number) metrics.get("recovery_attempts")).intValue());
        if (secondSucceeds) {
            assertEquals(ExecutionOutcome.Reason.COMPLETED, outcome.reason(), outcome.content());
            assertTrue(((Number) metrics.get("tokens_after")).longValue()
                    < ((Number) metrics.get("tokens_before")).longValue());
        } else {
            assertEquals(ExecutionOutcome.Reason.MODEL_ERROR, outcome.reason());
            assertTrue(outcome.content().contains("已完成一次压缩重试后仍然超出"), outcome.content());
        }
        assertTrue(history.stream().noneMatch(message -> message.content() != null
                && message.content().contains("TRUNCATED_PARTIAL")));
        return metrics;
    }

    private Map<String, Object> metrics(String name, ScenarioEnv env, List<LlmClient.Message> history,
                                        boolean recoverySuccess, List<String> facts) throws Exception {
        List<ConversationLedger.Entry> entries = env.ledger.readAll();
        ConversationLedger.Entry compaction = entries.stream()
                .filter(entry -> "compaction".equals(entry.event()))
                .reduce((first, second) -> second)
                .orElse(null);
        assertNotNull(compaction, "场景必须产生压缩事件: " + name);
        long before = ((Number) compaction.metadata().get("tokensBefore")).longValue();
        long after = ((Number) compaction.metadata().get("tokensAfter")).longValue();
        long recoveryAttempts = entries.stream()
                .filter(entry -> ConversationLedger.VIEW_CHECKPOINT_EVENT.equals(entry.event()))
                .filter(entry -> "overflow_recovery".equals(entry.source()))
                .count();
        String joinedHistory = history.stream()
                .map(LlmClient.Message::content)
                .filter(java.util.Objects::nonNull)
                .reduce("", (left, right) -> left + "\n" + right);
        boolean factsRetained = facts.stream().allMatch(joinedHistory::contains);
        boolean protocolValid = protocolValid(history.subList(1, history.size()));
        int duplicateExecutions = env.registry.duplicateExecutions();

        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("scenario", name);
        metrics.put("tokens_before", before);
        metrics.put("tokens_after", after);
        metrics.put("compression_ratio", round4(before == 0 ? 0.0d : (double) after / before));
        metrics.put("reduction_percent", round1(before == 0 ? 0.0d : (1.0d - (double) after / before) * 100.0d));
        metrics.put("strategy", compaction.metadata().get("strategy"));
        metrics.put("summary_calls", env.client.summaryCalls);
        metrics.put("recovery_attempts", recoveryAttempts);
        metrics.put("recovery_success", recoveryAttempts > 0 ? recoverySuccess : null);
        metrics.put("duplicate_tool_executions", duplicateExecutions);
        metrics.put("protocol_valid", protocolValid);
        metrics.put("key_facts_retained", factsRetained);
        metrics.put("outcome_reason", recoverySuccess ? "COMPLETED" : "MODEL_ERROR");
        return metrics;
    }

    private static ScenarioEnv env(Path project, String sessionId, int window) throws Exception {
        Path projectDir = Files.createDirectories(project);
        OfflineClient client = new OfflineClient(window);
        StubToolRegistry registry = new StubToolRegistry(projectDir);
        Agent agent = new Agent(client, registry);
        agent.setRenderer(new SilentRenderer());
        agent.setCompactionSettings(SETTINGS);
        ConversationLedger ledger = ConversationLedger.open(projectDir.resolve("history"), sessionId);
        agent.setConversationLedger(ledger);
        return new ScenarioEnv(client, registry, agent, ledger);
    }

    private static boolean protocolValid(List<LlmClient.Message> messages) {
        if (messages.isEmpty() || "tool".equals(messages.get(0).role())) {
            return false;
        }
        Set<String> pending = new LinkedHashSet<>();
        Set<String> seen = new LinkedHashSet<>();
        for (LlmClient.Message message : messages) {
            if ("system".equals(message.role())) {
                return false;
            }
            if ("assistant".equals(message.role())) {
                if (!pending.isEmpty()) {
                    return false;
                }
                if (message.toolCalls() != null) {
                    for (LlmClient.ToolCall call : message.toolCalls()) {
                        pending.add(call.id());
                        seen.add(call.id());
                    }
                }
            } else if ("tool".equals(message.role())) {
                if (!seen.contains(message.toolCallId())) {
                    return false;
                }
                pending.remove(message.toolCallId());
            }
        }
        return pending.isEmpty();
    }

    private static LlmClient.ChatResponse textResponse(String content) {
        return new LlmClient.ChatResponse("assistant", content, null, List.of(),
                20, 10, 0, null, false, "stop");
    }

    private static LlmClient.ChatResponse toolCallResponse(String id, String name, String args) {
        return new LlmClient.ChatResponse("assistant", "", null,
                List.of(new LlmClient.ToolCall(id, new LlmClient.ToolCall.Function(name, args))),
                20, 5, 0, null, false, "tool_calls");
    }

    private static LlmClient.ChatResponse truncatedResponse(String content) {
        return new LlmClient.ChatResponse("assistant", content, null, List.of(),
                20, 10, 0, null, false, "length");
    }

    private static double round4(double value) {
        return BigDecimal.valueOf(value).setScale(4, RoundingMode.HALF_UP).doubleValue();
    }

    private static double round1(double value) {
        return BigDecimal.valueOf(value).setScale(1, RoundingMode.HALF_UP).doubleValue();
    }

    private static String structuredSummary(String prompt) {
        Set<String> facts = new LinkedHashSet<>();
        Matcher matcher = FACT_PATTERN.matcher(prompt);
        while (matcher.find()) {
            facts.add(matcher.group());
        }
        String renderedFacts = facts.isEmpty() ? "未记录" : String.join(", ", facts);
        boolean turnPrefix = prompt.contains("本轮前半部分消息")
                || prompt.contains("## Original Request");
        if (turnPrefix) {
            return "## Original Request\n" + renderedFacts + "\n"
                    + "## Early Progress\n已读取文件\n"
                    + "## Context for Suffix\n保留最近消息\n"
                    + "## Modified Files\n未修改\n"
                    + "## Tool Outcomes\n" + renderedFacts + "\n"
                    + "## Remaining Work\n继续回答\n"
                    + "## Constraints\n遵守用户要求\n";
        }
        return "## 当前目标与成功条件\n继续当前任务\n"
                + "## 用户要求与已确认决定\n保留 " + renderedFacts + "\n"
                + "## 已完成工作及证据\n" + renderedFacts + "\n"
                + "## 未解决问题与下一步\n继续回答\n";
    }

    private record ScenarioEnv(OfflineClient client, StubToolRegistry registry, Agent agent,
                               ConversationLedger ledger) {
    }

    @FunctionalInterface
    private interface NormalStep {
        LlmClient.ChatResponse run() throws IOException;
    }

    private static final class OfflineClient implements LlmClient {
        private final int window;
        private final Deque<NormalStep> normalSteps = new ArrayDeque<>();
        private int summaryCalls;

        private OfflineClient(int window) {
            this.window = window;
        }

        private void normal(ChatResponse response) {
            normalSteps.add(() -> response);
        }

        private void failure(IOException failure) {
            normalSteps.add(() -> {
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
                    && messages.get(0).content().contains(SUMMARY_SYSTEM_MARKER);
            if (summary) {
                summaryCalls++;
                String prompt = messages.get(1) == null ? "" : messages.get(1).content();
                return new ChatResponse("assistant", structuredSummary(prompt == null ? "" : prompt),
                        null, List.of(), 30, 20, 0, null, true, "stop");
            }
            NormalStep step = normalSteps.poll();
            if (step == null) {
                throw new IOException("missing offline scripted response");
            }
            return step.run();
        }

        @Override
        public int maxContextWindow() {
            return window;
        }

        @Override
        public String getModelName() {
            return "offline-fake";
        }

        @Override
        public String getProviderName() {
            return "offline-eval";
        }
    }

    private static final class StubToolRegistry extends ToolRegistry {
        private final List<ToolInvocation> executions = new ArrayList<>();
        private String resultText = "TOOL_OUTPUT";

        private StubToolRegistry(Path project) {
            setProjectPath(project.toString());
        }

        private int duplicateExecutions() {
            long distinct = executions.stream().map(ToolInvocation::id).distinct().count();
            return executions.size() - (int) distinct;
        }

        @Override
        public List<ToolExecutionResult> executeTools(List<ToolInvocation> invocations) {
            executions.addAll(invocations);
            List<ToolExecutionResult> results = new ArrayList<>();
            for (ToolInvocation invocation : invocations) {
                results.add(new ToolExecutionResult(
                        invocation.id(), invocation.name(), invocation.argumentsJson(),
                        resultText, 1L, false, List.of()));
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
