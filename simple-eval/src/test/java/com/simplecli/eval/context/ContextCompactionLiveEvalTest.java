package com.simplecli.eval.context;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.simplecli.agent.Agent;
import com.simplecli.agent.ExecutionOutcome;
import com.simplecli.config.LlmClientFactory;
import com.simplecli.config.SimpleCliConfig;
import com.simplecli.context.CompactionSettings;
import com.simplecli.core.ToolExecutionResult;
import com.simplecli.core.ToolInvocation;
import com.simplecli.history.ConversationLedger;
import com.simplecli.hitl.ApprovalRequest;
import com.simplecli.hitl.ApprovalResult;
import com.simplecli.llm.LlmClient;
import com.simplecli.render.Renderer;
import com.simplecli.tool.ToolRegistry;
import com.simplecli.tui.StatusInfo;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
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
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实模型摘要调用评测：主流程（工具调用、溢出/截断错误、恢复后的回答）仍由脚本控制，
 * 但所有摘要/修复调用都走真实 Provider。
 *
 * <p>这是有意的取舍：只替换摘要模型，目的是让成本可控、输出可复现，并单独观察真实摘要
 * 模型是否遵守栏目格式、保留关键事实、产生可用压缩结果。它不是完整真实 Agent 评测，
 * 不能当作正式榜单或端到端真实模型成功率。</p>
 *
 * <p>默认跳过；先设置系统属性 {@code -Dsimplecli.test.context.live=true} 才会发起真实模型请求。
 * 可用 {@code -Dsimplecli.test.context.provider=deepseek}、
 * {@code -Dsimplecli.test.context.model=deepseek-flash} 指定供应商和模型。需要环境变量或
 * SimpleCliConfig 中存在对应 API Key。费用由实际响应中的 usage 统计并写入本地报告。</p>
 */
@EnabledIfSystemProperty(named = "simplecli.test.context.live", matches = "true")
class ContextCompactionLiveEvalTest {

    private static final CompactionSettings SETTINGS =
            new CompactionSettings(true, true, 16_384, 40);
    private static final String SUMMARY_SYSTEM_MARKER = "对话摘要助手";

    @TempDir
    Path tempDir;

    @Test
    void runsRealSummaryModelScenariosAndReportsMetrics() throws Exception {
        String provider = System.getProperty("simplecli.test.context.provider", "deepseek").trim();
        String requestedModel = System.getProperty("simplecli.test.context.model", "").trim();
        SimpleCliConfig config = SimpleCliConfig.load();
        String model = requestedModel.isEmpty() ? config.getStartupModel(provider) : requestedModel;
        LlmClient real = LlmClientFactory.create(provider, model, config);
        if (real == null) {
            Assumptions.abort("没有可用的 " + provider + " API Key，跳过真实模型评测");
        }
        if (model == null || model.isBlank()) {
            model = real.getModelName();
        }

        List<Map<String, Object>> scenarios = new ArrayList<>();
        scenarios.add(runThresholdScenario(tempDir.resolve("threshold"), real));
        scenarios.add(runSingleTurnScenario(tempDir.resolve("single-turn"), real));
        scenarios.add(runOverflowScenario(tempDir.resolve("overflow"), real));

        long totalBefore = 0;
        long totalAfter = 0;
        int summaryCallsTotal = 0;
        long summaryInputTotal = 0;
        long summaryOutputTotal = 0;
        int recoveryAttempts = 0;
        int recoverySuccesses = 0;
        int duplicateToolExecutions = 0;
        int protocolValid = 0;
        int factsRetained = 0;
        for (Map<String, Object> scenario : scenarios) {
            totalBefore += ((Number) scenario.get("tokens_before")).longValue();
            totalAfter += ((Number) scenario.get("tokens_after")).longValue();
            summaryCallsTotal += ((Number) scenario.get("summary_calls")).intValue();
            summaryInputTotal += ((Number) scenario.get("summary_input_tokens")).longValue();
            summaryOutputTotal += ((Number) scenario.get("summary_output_tokens")).longValue();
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
        double aggregateRatio = totalBefore == 0 ? 0.0d : (double) totalAfter / totalBefore;
        double recoveryRate = recoveryAttempts == 0
                ? 0.0d
                : (double) recoverySuccesses / recoveryAttempts;

        Map<String, Object> aggregate = new LinkedHashMap<>();
        aggregate.put("scenarios", scenarios.size());
        aggregate.put("tokens_before_total", totalBefore);
        aggregate.put("tokens_after_total", totalAfter);
        aggregate.put("compression_ratio", round4(aggregateRatio));
        aggregate.put("reduction_percent", round1((1.0d - aggregateRatio) * 100.0d));
        aggregate.put("summary_calls_total", summaryCallsTotal);
        aggregate.put("summary_input_tokens", summaryInputTotal);
        aggregate.put("summary_output_tokens", summaryOutputTotal);
        aggregate.put("recovery_attempts", recoveryAttempts);
        aggregate.put("recovery_successes", recoverySuccesses);
        aggregate.put("recovery_success_rate", round4(recoveryRate));
        aggregate.put("duplicate_tool_executions", duplicateToolExecutions);
        aggregate.put("protocol_integrity", protocolValid + "/" + scenarios.size());
        aggregate.put("key_fact_retention", factsRetained + "/" + scenarios.size());

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("mode", "live_real_summary_model_scripted_main_flow_not_full_agent_benchmark");
        report.put("provider", provider);
        report.put("model", model);
        report.put("note", "摘要/结构修复调用走真实模型并读取真实 usage；主流程响应、工具执行、"
                + "溢出/截断错误与恢复后的回答由确定性脚本提供，用于以可控成本验证真实摘要模型"
                + "与压缩/恢复流程的集成，不代表完整 Agent 的真实模型成功率或正式榜单");
        report.put("scenarios", scenarios);
        report.put("aggregate", aggregate);

        String json = new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(report);
        Path reportFile = Path.of("target", "context-compaction-live-eval.json");
        Files.createDirectories(reportFile.getParent());
        Files.writeString(reportFile, json + System.lineSeparator(), StandardCharsets.UTF_8);
        System.out.println("[live-eval] " + json);

        assertTrue(totalAfter < totalBefore, "真实摘要后总 Token 应下降");
        assertEquals(0, duplicateToolExecutions, "恢复路径不能重复执行工具");
        assertEquals(scenarios.size(), protocolValid, "所有场景恢复后的工具协议完整");
        assertEquals(scenarios.size(), factsRetained, "真实摘要应保留关键事实");
    }

    private Map<String, Object> runThresholdScenario(Path project, LlmClient real) throws Exception {
        ScenarioEnv env = env(project, "live-threshold", 16_000, real);
        env.agent.resumeConversation("live-threshold-seed", List.of(
                LlmClient.Message.user("旧任务 FACT-LIVE-OLD-001 " + "p".repeat(50_000)),
                LlmClient.Message.assistant("旧任务回答"),
                LlmClient.Message.user("最近问题 FACT-LIVE-RECENT-002 " + "r".repeat(300)),
                LlmClient.Message.assistant("最近回答")));
        env.registry.resultText = "TOOL_OUTPUT FACT-LIVE-TOOL-003 " + "x".repeat(1_200);
        env.client.normal(toolCallResponse("live-call-threshold", "read_file", "{\"path\":\"live-big.txt\"}"));
        env.client.normal(textResponse("真实摘要阈值场景最终回答"));

        ExecutionOutcome outcome = env.agent.runWithOutcome("现在检查文件");

        List<LlmClient.Message> history = env.agent.getConversationHistory();
        assertEquals(ExecutionOutcome.Reason.COMPLETED, outcome.reason(), outcome.content());
        assertEquals(1, env.registry.executions.size());
        assertEquals(0, env.registry.duplicateExecutions());
        Map<String, Object> metrics = metrics(
                "real_threshold_compaction_preserve_recent", env, history,
                List.of("FACT-LIVE-OLD-001", "FACT-LIVE-RECENT-002", "FACT-LIVE-TOOL-003"));
        assertEquals("full_summary", metrics.get("strategy"));
        assertEquals(0, ((Number) metrics.get("recovery_attempts")).intValue());
        assertTrue(((Number) metrics.get("summary_calls")).intValue() >= 1);
        assertTrue(((Number) metrics.get("tokens_after")).longValue()
                < ((Number) metrics.get("tokens_before")).longValue());
        return metrics;
    }

    private Map<String, Object> runSingleTurnScenario(Path project, LlmClient real) throws Exception {
        ScenarioEnv env = env(project, "live-single-turn", 16_000, real);
        env.registry.resultText = "TOOL_OUTPUT FACT-LIVE-TOOL-011 " + "t".repeat(12_000);
        env.client.normal(toolCallResponse("live-call-single", "read_file", "{\"path\":\"live-long.txt\"}"));
        env.client.normal(textResponse("真实单轮场景最终回答"));

        String request = "单轮长请求 FACT-LIVE-REQ-010 " + "q".repeat(40_000);
        ExecutionOutcome outcome = env.agent.runWithOutcome(request);

        List<LlmClient.Message> history = env.agent.getConversationHistory();
        assertEquals(ExecutionOutcome.Reason.COMPLETED, outcome.reason(), outcome.content());
        assertEquals(1, env.registry.executions.size());
        assertEquals(0, env.registry.duplicateExecutions());
        Map<String, Object> metrics = metrics(
                "real_single_turn_long_task", env, history,
                List.of("FACT-LIVE-REQ-010", "FACT-LIVE-TOOL-011"));
        assertEquals("turn_prefix_summary", metrics.get("strategy"));
        assertEquals(0, ((Number) metrics.get("recovery_attempts")).intValue());
        assertTrue(((Number) metrics.get("summary_calls")).intValue() >= 1);
        assertTrue(((Number) metrics.get("tokens_after")).longValue()
                < ((Number) metrics.get("tokens_before")).longValue());
        return metrics;
    }

    private Map<String, Object> runOverflowScenario(Path project, LlmClient real) throws Exception {
        ScenarioEnv env = env(project, "live-overflow", 128_000, real);
        env.registry.resultText = "TOOL_OUTPUT FACT-LIVE-TOOL-021 " + "x".repeat(1_200);

        env.client.normal(toolCallResponse("live-call-seed", "write_file",
                "{\"path\":\"live-seed.txt\",\"content\":\"seed side effect\"}"));
        env.client.normal(textResponse("种子回答"));
        ExecutionOutcome seed = env.agent.runWithOutcome(
                "种子问题 FACT-LIVE-SEED-020 " + "q".repeat(500));
        assertEquals(ExecutionOutcome.Reason.COMPLETED, seed.reason(), seed.content());
        assertEquals(1, env.registry.executions.size());

        env.client.failure(new IOException("maximum context length exceeded"));
        env.client.normal(textResponse("恢复后的回答"));
        ExecutionOutcome outcome = env.agent.runWithOutcome("第二个问题");

        List<LlmClient.Message> history = env.agent.getConversationHistory();
        assertEquals(ExecutionOutcome.Reason.COMPLETED, outcome.reason(), outcome.content());
        assertEquals(1, env.registry.executions.size(), "恢复不能重复执行已完成的工具");
        assertEquals(0, env.registry.duplicateExecutions());
        Map<String, Object> metrics = metrics(
                "real_overflow_recovery_success", env, history,
                List.of("FACT-LIVE-SEED-020", "FACT-LIVE-TOOL-021"));
        assertEquals(1, ((Number) metrics.get("recovery_attempts")).intValue());
        assertEquals(Boolean.TRUE, metrics.get("recovery_success"));
        assertTrue(((Number) metrics.get("summary_calls")).intValue() >= 1);
        return metrics;
    }

    private Map<String, Object> metrics(String name, ScenarioEnv env, List<LlmClient.Message> history,
                                        List<String> facts) throws Exception {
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

        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("scenario", name);
        metrics.put("tokens_before", before);
        metrics.put("tokens_after", after);
        metrics.put("compression_ratio", round4(before == 0 ? 0.0d : (double) after / before));
        metrics.put("reduction_percent", round1(before == 0 ? 0.0d
                : (1.0d - (double) after / before) * 100.0d));
        metrics.put("strategy", compaction.metadata().get("strategy"));
        metrics.put("summary_calls", env.client.summaryCalls.get());
        metrics.put("summary_input_tokens", env.client.summaryInputTokens.get());
        metrics.put("summary_output_tokens", env.client.summaryOutputTokens.get());
        metrics.put("summary_duration_ms", env.client.summaryDurationMs.get());
        metrics.put("recovery_attempts", recoveryAttempts);
        metrics.put("recovery_success", recoveryAttempts > 0);
        metrics.put("duplicate_tool_executions", env.registry.duplicateExecutions());
        metrics.put("protocol_valid", protocolValid);
        metrics.put("key_facts_retained", factsRetained);
        metrics.put("outcome_reason", "COMPLETED");
        return metrics;
    }

    private static ScenarioEnv env(Path project, String sessionId, int window, LlmClient real)
            throws Exception {
        Path projectDir = Files.createDirectories(project);
        LiveSummaryClient client = new LiveSummaryClient(window, real);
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

    private static double round4(double value) {
        return BigDecimal.valueOf(value).setScale(4, RoundingMode.HALF_UP).doubleValue();
    }

    private static double round1(double value) {
        return BigDecimal.valueOf(value).setScale(1, RoundingMode.HALF_UP).doubleValue();
    }

    private record ScenarioEnv(LiveSummaryClient client, StubToolRegistry registry, Agent agent,
                               ConversationLedger ledger) {
    }

    @FunctionalInterface
    private interface NormalStep {
        LlmClient.ChatResponse run() throws IOException;
    }

    /** 主流程响应按脚本返回；摘要请求（带摘要助手 system 且 tools 为 null）转发给真实模型。 */
    private static final class LiveSummaryClient implements LlmClient {
        private final int window;
        private final LlmClient real;
        private final Deque<NormalStep> normalSteps = new ArrayDeque<>();
        private final AtomicLong summaryCalls = new AtomicLong();
        private final AtomicLong summaryInputTokens = new AtomicLong();
        private final AtomicLong summaryOutputTokens = new AtomicLong();
        private final AtomicLong summaryDurationMs = new AtomicLong();

        private LiveSummaryClient(int window, LlmClient real) {
            this.window = window;
            this.real = real;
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
                long started = System.nanoTime();
                summaryCalls.incrementAndGet();
                ChatResponse response = real.chat(messages, null);
                summaryDurationMs.addAndGet(Math.max(0L,
                        (System.nanoTime() - started) / 1_000_000L));
                if (response != null && response.usagePresent()) {
                    summaryInputTokens.addAndGet(Math.max(0, response.inputTokens()));
                    summaryOutputTokens.addAndGet(Math.max(0, response.outputTokens()));
                }
                return response;
            }
            NormalStep step = normalSteps.poll();
            if (step == null) {
                throw new IOException("missing live-eval scripted response");
            }
            return step.run();
        }

        @Override
        public int maxContextWindow() {
            return window;
        }

        @Override
        public String getModelName() {
            return real.getModelName();
        }

        @Override
        public String getProviderName() {
            return real.getProviderName();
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
