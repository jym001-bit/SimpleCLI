package com.simplecli.cli;

import com.simplecli.agent.ExecutionOutcome;
import com.simplecli.llm.LlmClient;
import com.simplecli.runtime.RootTaskLlmClient;
import com.simplecli.runtime.RootTaskScope;
import com.simplecli.runtime.api.RuntimeApiServer;
import com.simplecli.runtime.api.RuntimeThreadStore;
import com.simplecli.runtime.task.DurableTask;
import com.simplecli.runtime.task.DurableTaskManager;
import com.simplecli.runtime.task.TaskStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * P2 回归：无界面执行（HTTP Runtime API、后台任务）必须计入根任务请求预算
 * （分层重构计划书第 8 页「统一请求预算与错误传递」）。
 *
 * <p>修复前 runHeadlessTask 把裸客户端直接交给 Agent：不包装、不建根任务，
 * 上限设 1 时模拟供应商收到 2 次请求而预算计数为 0；包装后底层确实只收到
 * 1 次，但预算异常被 Agent 的通用异常处理覆盖成 EXECUTION_ERROR。</p>
 */
class HeadlessRequestBudgetTest {
    private static final String PROMPT = "请先用 glob_files 查看 pom.xml，然后一句话总结这个项目。";

    /** 预算 1 次时，无界面执行的底层供应商最多收到 1 次请求，原因是明确的预算终止。 */
    @Test
    void headlessExecutionCountsAgainstRootRequestBudget(@TempDir Path tempDir) throws Exception {
        String oldLimit = System.getProperty("simplecli.root.model.request.limit");
        String oldHome = System.getProperty("user.home");
        String oldLogDir = System.getProperty("simplecli.log.dir");
        System.setProperty("simplecli.root.model.request.limit", "1");
        System.setProperty("user.home", tempDir.toString());
        pointLogsBackAtRealHome(oldHome);
        try {
            CountingClient provider = provider();
            ExecutionOutcome outcome = HeadlessTaskEntry.runHeadlessTask(PROMPT, provider);
            assertEquals(1, provider.calls.get(), "预算 1 次时底层供应商最多收到 1 次请求");
            assertEquals(ExecutionOutcome.Reason.MODEL_REQUEST_BUDGET_EXCEEDED, outcome.reason(),
                    "预算耗尽必须保留为明确终止原因，不能预算计 0 次后照常完成");
        } finally {
            restore("simplecli.root.model.request.limit", oldLimit);
            restore("user.home", oldHome);
            restore("simplecli.log.dir", oldLogDir);
        }
    }

    /**
     * 复现「包装后只收到 1 次，但返回通用执行错误」：调用方已建根任务并包装客户端时，
     * 预算异常必须转成 MODEL_REQUEST_BUDGET_EXCEEDED，不得落成通用执行错误。
     */
    @Test
    void wrappedHeadlessExecutionReportsBudgetReasonNotGenericError(@TempDir Path tempDir) throws Exception {
        String oldLimit = System.getProperty("simplecli.root.model.request.limit");
        String oldHome = System.getProperty("user.home");
        String oldLogDir = System.getProperty("simplecli.log.dir");
        System.setProperty("simplecli.root.model.request.limit", "1");
        System.setProperty("user.home", tempDir.toString());
        pointLogsBackAtRealHome(oldHome);
        try (RootTaskScope root = new RootTaskScope()) {
            CountingClient provider = provider();
            ExecutionOutcome outcome = root.run(() ->
                    HeadlessTaskEntry.runHeadlessTask(PROMPT, RootTaskLlmClient.wrap(provider)));
            assertEquals(1, provider.calls.get(), "预算 1 次时底层供应商最多收到 1 次请求");
            assertEquals(ExecutionOutcome.Reason.MODEL_REQUEST_BUDGET_EXCEEDED, outcome.reason(),
                    "预算异常必须转成明确的预算终止原因，不能被通用异常处理覆盖");
        } finally {
            restore("simplecli.root.model.request.limit", oldLimit);
            restore("user.home", oldHome);
            restore("simplecli.log.dir", oldLogDir);
        }
    }

    /**
     * 08-P2 验收（后台任务入口）：任务经统一无界面入口执行，预算 1 次时第 2 次请求被拒，
     * 任务行保持既有 failed 状态语义，但终止原因必须是明确的 MODEL_REQUEST_BUDGET_EXCEEDED，
     * 不能落成通用执行错误。
     */
    @Test
    void backgroundTaskBudgetExhaustionKeepsExplicitReason(@TempDir Path tempDir) throws Exception {
        String oldLimit = System.getProperty("simplecli.root.model.request.limit");
        String oldHome = System.getProperty("user.home");
        String oldLogDir = System.getProperty("simplecli.log.dir");
        System.setProperty("simplecli.root.model.request.limit", "1");
        System.setProperty("user.home", tempDir.toString());
        pointLogsBackAtRealHome(oldHome);
        try {
            CountingClient provider = provider();
            try (DurableTaskManager manager = new DurableTaskManager(tempDir.resolve("tasks.db"),
                    prompt -> HeadlessTaskEntry.runHeadlessTask(prompt, provider), 1)) {
                manager.start();
                DurableTask task = manager.enqueue(PROMPT);
                DurableTask terminal = waitForTerminal(manager, task.id());
                assertEquals(TaskStatus.FAILED, terminal.status(), "预算耗尽保持既有 failed 状态语义");
                assertEquals(ExecutionOutcome.Reason.MODEL_REQUEST_BUDGET_EXCEEDED, terminal.reason(),
                        "后台任务的终止原因必须是明确的预算终止");
                assertEquals(1, provider.calls.get(), "预算 1 次时底层供应商最多收到 1 次请求");
            }
        } finally {
            restore("simplecli.root.model.request.limit", oldLimit);
            restore("user.home", oldHome);
            restore("simplecli.log.dir", oldLogDir);
        }
    }

    /**
     * 08-P2 验收（HTTP Runtime API 入口）：turn 经统一无界面入口执行，预算 1 次时
     * 第 2 次请求被拒，终态事件必须是 turn.failed 且 reason 为 MODEL_REQUEST_BUDGET_EXCEEDED。
     */
    @Test
    void httpTurnBudgetExhaustionKeepsExplicitReason(@TempDir Path tempDir) throws Exception {
        String oldLimit = System.getProperty("simplecli.root.model.request.limit");
        String oldHome = System.getProperty("user.home");
        String oldLogDir = System.getProperty("simplecli.log.dir");
        System.setProperty("simplecli.root.model.request.limit", "1");
        System.setProperty("user.home", tempDir.toString());
        pointLogsBackAtRealHome(oldHome);
        try {
            CountingClient provider = provider();
            try (RuntimeThreadStore store = new RuntimeThreadStore(tempDir.resolve("runtime.db"));
                 RuntimeApiServer server = new RuntimeApiServer(store,
                         prompt -> HeadlessTaskEntry.runHeadlessTask(prompt, provider), 0, "secret")) {
                server.start();
                HttpClient client = HttpClient.newHttpClient();
                String base = "http://127.0.0.1:" + server.port();
                HttpResponse<String> created = client.send(
                        http(client, base + "/v1/threads", "POST", ""),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, created.statusCode());
                String threadId = extract(created.body(), "thread_");
                HttpResponse<String> turn = client.send(
                        http(client, base + "/v1/threads/" + threadId + "/turns", "POST",
                                "{\"input\":\"" + PROMPT + "\"}"),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(202, turn.statusCode(), "turn 一律先 202 异步受理");
                String events = waitForTurnTerminal(client, base, threadId);
                assertTrue(events.contains("turn.failed"), "预算耗尽的 turn 以 failed 终态收尾: " + events);
                assertTrue(events.contains("MODEL_REQUEST_BUDGET_EXCEEDED"),
                        "终态事件必须携带明确的预算终止原因: " + events);
                assertEquals(1, provider.calls.get(), "预算 1 次时底层供应商最多收到 1 次请求");
            }
        } finally {
            restore("simplecli.root.model.request.limit", oldLimit);
            restore("user.home", oldHome);
            restore("simplecli.log.dir", oldLogDir);
        }
    }

    /** 轮询任务行直到终态，超时失败。 */
    private static DurableTask waitForTerminal(DurableTaskManager manager, String id) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            DurableTask task = manager.find(id).orElseThrow();
            if (task.terminal()) {
                return task;
            }
            Thread.sleep(20);
        }
        fail("task did not finish in time");
        return null;
    }

    private static HttpRequest http(HttpClient client, String url, String method, String body) {
        HttpRequest.BodyPublisher publisher = body == null || body.isEmpty()
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body);
        return HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(3))
                .header("Authorization", "Bearer secret")
                .header("Content-Type", "application/json")
                .method(method, publisher)
                .build();
    }

    /** 轮询事件流直到出现终态事件，返回全部事件文本。 */
    private static String waitForTurnTerminal(HttpClient client, String base, String threadId) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            HttpResponse<String> response = client.send(
                    http(client, base + "/v1/threads/" + threadId + "/events", "GET", ""),
                    HttpResponse.BodyHandlers.ofString());
            if (response.body().contains("turn.completed") || response.body().contains("turn.failed")) {
                return response.body();
            }
            Thread.sleep(30);
        }
        fail("turn did not reach a terminal event in time");
        return "";
    }

    private static String extract(String body, String prefix) {
        int start = body.indexOf(prefix);
        assertTrue(start >= 0, body);
        int end = body.indexOf('"', start);
        return body.substring(start, end);
    }

    /**
     * 日志框架按 user.home 解析输出目录并把句柄留在目录里；隔离会话数据时把日志指回
     * 真实 home，避免 JUnit 清理临时目录时被 simplecli.log 句柄卡住。
     */
    private static void pointLogsBackAtRealHome(String realHome) {
        if (realHome != null && !realHome.isBlank()) {
            System.setProperty("simplecli.log.dir", Path.of(realHome, ".simplecli", "logs").toString());
        }
    }

    private static CountingClient provider() {
        return new CountingClient(List.of(
                new LlmClient.ChatResponse("assistant", "先查工程文件。",
                        List.of(new LlmClient.ToolCall("call_1",
                                new LlmClient.ToolCall.Function("glob_files", "{\"pattern\":\"pom.xml\"}"))),
                        1, 1),
                new LlmClient.ChatResponse("assistant", "这是一个 Maven 管理的 Java 项目。", null, 1, 1)));
    }

    private static void restore(String key, String old) {
        if (old == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, old);
        }
    }

    /** 按脚本回放响应并统计底层收到几次请求的假供应商。 */
    private static final class CountingClient implements LlmClient {
        final AtomicInteger calls = new AtomicInteger();
        private final Queue<ChatResponse> responses;

        private CountingClient(List<ChatResponse> responses) {
            this.responses = new ArrayDeque<>(responses);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            return chat(messages, tools, StreamListener.NO_OP);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener)
                throws IOException {
            calls.incrementAndGet();
            ChatResponse response = responses.poll();
            if (response == null) {
                throw new IOException("脚本响应耗尽");
            }
            return response;
        }

        @Override
        public String getModelName() {
            return "budget-test-model";
        }

        @Override
        public String getProviderName() {
            return "budget-test-provider";
        }
    }
}
