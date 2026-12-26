package com.simplecli.wechat;

import com.simplecli.agent.ExecutionOutcome;
import com.simplecli.ai.runtime.CancellationContext;
import com.simplecli.ai.runtime.CancellationToken;
import com.simplecli.llm.LlmClient;
import com.simplecli.runtime.RootTaskScope;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class WechatAgentSessionTest {
    @TempDir Path workspace;
    private final Map<String, String> properties = new LinkedHashMap<>();

    @BeforeEach void isolateSession() {
        if (System.getProperty("simplecli.log.dir") == null) {
            set("simplecli.log.dir", Path.of(System.getProperty("user.home"), ".simplecli", "logs").toString());
        }
        set("user.home", workspace.resolve("home").toString());
        set("simplecli.memory.auto.extract.enabled", "false");
        set("simplecli.root.model.request.limit", "1");
    }

    @AfterEach void restoreProperties() {
        properties.forEach((key, value) -> {
            if (value == null) System.clearProperty(key); else System.setProperty(key, value);
        });
    }

    @Test void secondModelRequestIsBlockedAndBudgetReasonIsReported() throws Exception {
        Files.writeString(workspace.resolve("notes.txt"), "local evidence");
        AtomicInteger calls = new AtomicInteger();
        LlmClient provider = client(listener -> {
            if (calls.incrementAndGet() == 1) {
                return new LlmClient.ChatResponse("assistant", "", List.of(new LlmClient.ToolCall("read",
                        new LlmClient.ToolCall.Function("read_file", "{\"path\":\"notes.txt\"}"))), 2, 2);
            }
            return answer("第二轮结果");
        });
        try (WechatAgentSession session = session(provider, text -> {})) {
            var outcome = session.submit("请读取 notes.txt 并总结。").get(5, TimeUnit.SECONDS);
            assertEquals(ExecutionOutcome.Reason.MODEL_REQUEST_BUDGET_EXCEEDED, outcome.reason());
            assertEquals(1, calls.get());
            assertTrue(outcome.content().contains("local evidence"), "机器结果保留已取得的证据");
            assertEquals("⚠️ 根任务模型请求预算已耗尽。", session.awaitCurrent());
        }
    }

    @Test void stopTargetsTheSecondRunAndDoesNotLeakIntoTheThird() throws Exception {
        CountDownLatch secondEntered = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<CancellationToken> tokens = new ArrayList<>();
        List<Thread> workers = new ArrayList<>();
        LlmClient provider = client(listener -> {
            var root = RootTaskScope.current();
            assertNotNull(root);
            assertSame(root.token(), CancellationContext.current());
            assertFalse(root.token().isCancelled());
            tokens.add(root.token());
            workers.add(Thread.currentThread());
            if (tokens.size() == 2) {
                secondEntered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException stopped) {
                    assertTrue(CancellationContext.isCancelled());
                    interrupted.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException repeated) {
                        Thread.currentThread().interrupt();
                    }
                }
                throw new IOException("stopped");
            }
            return answer("正常结果");
        });
        CancellationToken callerToken = new CancellationToken();
        try (var ignored = CancellationContext.bind(callerToken);
             WechatAgentSession session = session(provider, text -> {})) {
            assertEquals(ExecutionOutcome.Reason.COMPLETED, session.submit("你好").get(5, TimeUnit.SECONDS).reason());
            assertTrue(session.hasPendingRun());
            assertThrows(IllegalStateException.class, () -> session.submit("不能覆盖未取走的回复"));
            assertTrue(session.awaitCurrent().contains("正常结果"));
            var second = session.submit("第二次问候");
            try {
                assertTrue(secondEntered.await(5, TimeUnit.SECONDS));
                session.cancel();
                assertTrue(interrupted.await(5, TimeUnit.SECONDS));
                assertTrue(session.isRunning(), "取消请求不是执行结束");
            } finally {
                release.countDown();
            }
            assertEquals(ExecutionOutcome.Reason.CANCELLED, second.get(5, TimeUnit.SECONDS).reason());
            assertEquals("已取消当前任务。", session.awaitCurrent());
            assertEquals(ExecutionOutcome.Reason.COMPLETED, session.submit("第三次问候").get(5, TimeUnit.SECONDS).reason());
            assertTrue(session.awaitCurrent().contains("正常结果"));
            assertSame(callerToken, CancellationContext.current());
            assertFalse(callerToken.isCancelled());
            assertSame(workers.get(0), workers.get(2));
            assertEquals(3, tokens.stream().distinct().count());
            assertFalse(tokens.get(0).isCancelled());
            assertTrue(tokens.get(1).isCancelled());
            assertFalse(tokens.get(2).isCancelled());
        }
    }

    @Test void normalReplyWritesLedgerWithoutTreeOrWorkspaceRestoreEvents() throws Exception {
        Path rawDir = workspace.resolve("home/.simplecli/history/raw");
        try (WechatAgentSession session = session(client(listener -> answer("微信回复")), text -> {})) {
            assertEquals(ExecutionOutcome.Reason.COMPLETED,
                    session.submit("你好").get(5, TimeUnit.SECONDS).reason());
        }
        assertTrue(Files.isDirectory(rawDir));
        List<Path> logs;
        try (var stream = Files.list(rawDir)) {
            logs = stream.filter(path -> path.getFileName().toString().endsWith(".jsonl")).toList();
        }
        assertFalse(logs.isEmpty(), "微信会话应写入审计日志");
        for (Path log : logs) {
            String content = Files.readString(log);
            assertFalse(content.contains("\"event\":\"turn_started\""), content);
            assertFalse(content.contains("\"event\":\"turn_committed\""), content);
            assertFalse(content.contains("workspace_restore_started"), content);
            assertFalse(content.contains("workspace_baseline_invalidated"), content);
            assertFalse(content.contains("\"source\":\"tree_switch\""), content);
        }
    }

    @Test void streamedReplyIsSplitAndNotSentTwice() throws Exception {
        String text = "甲".repeat(WechatRenderer.MAX_CHARS + 50);
        List<String> chunks = new ArrayList<>();
        LlmClient provider = client(listener -> {
            listener.onContentDelta(text);
            return answer(text);
        });
        try (WechatAgentSession session = session(provider, chunks::add)) {
            assertEquals(ExecutionOutcome.Reason.COMPLETED, session.submit("你好").get(5, TimeUnit.SECONDS).reason());
            assertEquals("", session.awaitCurrent());
            assertTrue(chunks.size() > 1);
            assertTrue(chunks.stream().allMatch(chunk -> chunk.length() <= WechatRenderer.MAX_CHARS));
            assertEquals(text, String.join("", chunks));
        }
    }

    private WechatAgentSession session(LlmClient provider, WechatMessageSender sender) {
        WechatAccount account = new WechatAccount("offline", "offline", "", "test-user", workspace.toString(), "", "");
        return new WechatAgentSession(account, sender, null, provider);
    }

    private void set(String key, String value) {
        properties.put(key, System.getProperty(key));
        System.setProperty(key, value);
    }

    private static LlmClient.ChatResponse answer(String text) {
        return new LlmClient.ChatResponse("assistant", text, null, 2, 2);
    }

    private static LlmClient client(Reply reply) {
        return new LlmClient() {
            @Override public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
                return reply.respond(StreamListener.NO_OP);
            }
            @Override public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) throws IOException {
                return reply.respond(listener);
            }
            @Override public String getModelName() { return "offline"; }
            @Override public String getProviderName() { return "offline"; }
            @Override public boolean managesRequestRetries() { return true; }
        };
    }

    @FunctionalInterface
    private interface Reply {
        LlmClient.ChatResponse respond(LlmClient.StreamListener listener) throws IOException;
    }
}
