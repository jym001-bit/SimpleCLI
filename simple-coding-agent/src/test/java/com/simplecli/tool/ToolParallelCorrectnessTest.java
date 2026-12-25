package com.simplecli.tool;

import com.simplecli.ai.runtime.CancellationContext;
import com.simplecli.ai.runtime.CancellationToken;
import com.simplecli.core.ToolExecutionResult;
import com.simplecli.core.ToolInvocation;
import com.simplecli.hitl.ApprovalRequest;
import com.simplecli.hitl.ApprovalResult;
import com.simplecli.hitl.HitlHandler;
import com.simplecli.hitl.HitlToolRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工具并行调度的额外正确性测试（独立于性能计时，默认随常规单测运行）。
 *
 * <p>覆盖：乱序完成时结果按输入位置/ID/内容对应；审批写入不能绕过审批；含浏览器工具整批串行；
 * 单个调用失败、整批取消、超过 4 个任务的批次无遗漏/重复/超并发上限；完整策略入口下原生
 * 注册表仍能并行写独立文件；生产 NetworkPolicy 仍拒绝回环地址；范围读取的 2000 行截断标记。</p>
 */
class ToolParallelCorrectnessTest {
    @TempDir
    Path tempDir;

    private String previousAuditDir;

    @BeforeEach
    void routeAuditLogToTempDir() {
        previousAuditDir = System.getProperty("simplecli.audit.dir");
        System.setProperty("simplecli.audit.dir", tempDir.resolve("audit").toString());
    }

    @AfterEach
    void restoreGlobalState() {
        WriteCoordinator.fileCriticalEntryProbe = null;
        WriteCoordinator.fileCriticalExitProbe = null;
        WriteCoordinator.beforeFileReplaceProbe = null;
        if (previousAuditDir == null) {
            System.clearProperty("simplecli.audit.dir");
        } else {
            System.setProperty("simplecli.audit.dir", previousAuditDir);
        }
    }

    // ------------------------------------------------------------------ 乱序完成与结果对应

    @Test
    void outOfOrderCompletionPreservesInputPositionsIdsAndContent() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("out-of-order"));
        for (int i = 1; i <= 4; i++) {
            Files.writeString(dir.resolve("f" + i + ".txt"), "content-" + i + "\n", StandardCharsets.UTF_8);
        }
        CountDownLatch allFourEntered = new CountDownLatch(4);
        CountDownLatch releaseR3 = new CountDownLatch(1);
        CountDownLatch releaseR2 = new CountDownLatch(1);
        CountDownLatch releaseR1 = new CountDownLatch(1);
        List<String> completionOrder = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger active = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();

        ToolRegistry registry = new ToolRegistry() {
            @Override
            public ToolOutput executeToolOutput(String name, String argumentsJson) {
                int current = active.incrementAndGet();
                peak.accumulateAndGet(current, Math::max);
                try {
                    if (!"read_file".equals(name)) {
                        return super.executeToolOutput(name, argumentsJson);
                    }
                    allFourEntered.countDown();
                    awaitLatch(allFourEntered, 5);
                    ToolOutput output = super.executeToolOutput(name, argumentsJson);
                    // 可控同步器强制严格逆序完成：r4 → r3 → r2 → r1（与输入顺序相反）
                    if (argumentsJson.contains("\"f4.txt\"")) {
                        completionOrder.add("r4");
                        releaseR3.countDown();
                    } else if (argumentsJson.contains("\"f3.txt\"")) {
                        awaitLatch(releaseR3, 5);
                        completionOrder.add("r3");
                        releaseR2.countDown();
                    } else if (argumentsJson.contains("\"f2.txt\"")) {
                        awaitLatch(releaseR2, 5);
                        completionOrder.add("r2");
                        releaseR1.countDown();
                    } else if (argumentsJson.contains("\"f1.txt\"")) {
                        awaitLatch(releaseR1, 5);
                        completionOrder.add("r1");
                    }
                    return output;
                } finally {
                    active.decrementAndGet();
                }
            }
        };
        registry.setProjectPath(dir.toString());
        List<ToolInvocation> batch = List.of(
                read("r1", "f1.txt"), read("r2", "f2.txt"), read("r3", "f3.txt"), read("r4", "f4.txt"));

        List<ToolExecutionResult> results = registry.executeTools(batch);

        assertEquals(4, results.size());
        for (int i = 0; i < 4; i++) {
            ToolExecutionResult result = results.get(i);
            assertEquals("r" + (i + 1), result.id(), "第 " + i + " 个结果 ID 必须对应原输入位置");
            assertEquals("read_file", result.name());
            assertTrue(result.successful(), result.result());
            assertEquals("文件内容:\ncontent-" + (i + 1) + "\n", result.result(),
                    "第 " + i + " 个结果内容必须来自第 " + (i + 1) + " 个调用");
        }
        assertEquals(4, peak.get(), "4 个只读调用应同时在工具入口内执行");
        assertEquals(List.of("r4", "r3", "r2", "r1"), completionOrder,
                "完成顺序应由同步器强制为与输入相反的顺序");
        assertNotEquals(List.of("r1", "r2", "r3", "r4"), completionOrder, "本用例必须实际产生乱序完成");
    }

    @Test
    void batchLargerThanFourNeverExceedsConcurrencyCapAndReturnsAllResults() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("nine-reads"));
        int total = 9;
        List<ToolInvocation> batch = new ArrayList<>();
        for (int i = 1; i <= total; i++) {
            Files.writeString(dir.resolve("f" + i + ".txt"), "content-" + i + "\n", StandardCharsets.UTF_8);
            batch.add(read("r" + i, "f" + i + ".txt"));
        }
        CountDownLatch firstWave = new CountDownLatch(ToolRegistry.MAX_PARALLEL_TOOLS);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        ToolRegistry registry = new ToolRegistry() {
            @Override
            public ToolOutput executeToolOutput(String name, String argumentsJson) {
                int current = active.incrementAndGet();
                peak.accumulateAndGet(current, Math::max);
                try {
                    if ("read_file".equals(name)) {
                        firstWave.countDown();
                        awaitLatch(firstWave, 5);
                    }
                    return super.executeToolOutput(name, argumentsJson);
                } finally {
                    active.decrementAndGet();
                }
            }
        };
        registry.setProjectPath(dir.toString());

        List<ToolExecutionResult> results = registry.executeTools(batch);

        assertEquals(total, results.size());
        Set<String> seenIds = new HashSet<>();
        for (int i = 0; i < total; i++) {
            ToolExecutionResult result = results.get(i);
            assertEquals("r" + (i + 1), result.id());
            assertTrue(seenIds.add(result.id()), "结果 ID 不得重复: " + result.id());
            assertTrue(result.successful(), result.result());
            assertFalse(result.timedOut());
            assertEquals("文件内容:\ncontent-" + (i + 1) + "\n", result.result());
        }
        assertEquals(ToolRegistry.MAX_PARALLEL_TOOLS, peak.get(),
                "9 个调用超过 4 个时，线程池仍应限制为最多 4 个同时执行");
        assertTrue(peak.get() <= ToolRegistry.MAX_PARALLEL_TOOLS);
    }

    // ------------------------------------------------------------------ 单个调用失败、取消

    @Test
    void singleReadFailureDoesNotDropOrDuplicateOtherResults() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("one-read-fails"));
        for (int i : new int[]{1, 2, 4, 5}) {
            Files.writeString(dir.resolve("f" + i + ".txt"), "content-" + i + "\n", StandardCharsets.UTF_8);
        }
        ToolRegistry registry = nativeRegistry(dir);
        List<ToolInvocation> batch = List.of(
                read("r1", "f1.txt"), read("r2", "f2.txt"), read("r3", "f3.txt"),
                read("r4", "f4.txt"), read("r5", "f5.txt"));

        List<ToolExecutionResult> results = registry.executeTools(batch);

        assertEquals(5, results.size(), "单个失败不能导致结果遗漏或重复");
        for (int i = 0; i < 5; i++) {
            ToolExecutionResult result = results.get(i);
            assertEquals("r" + (i + 1), result.id());
            assertEquals("read_file", result.name());
            assertFalse(result.timedOut());
            if (i == 2) {
                assertFalse(result.successful(), "缺失文件的读取必须失败");
                assertTrue(result.result().startsWith("读取文件失败"), result.result());
            } else {
                assertTrue(result.successful(), result.result());
                assertEquals("文件内容:\ncontent-" + (i + 1) + "\n", result.result());
            }
        }
    }

    @Test
    void mixedWriteBatchWithOneFailureStillReturnsEveryResultInOrder() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("one-write-fails"));
        Files.writeString(dir.resolve("a.txt"), "A0\n", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("c.txt"), "stale\n", StandardCharsets.UTF_8);
        ToolRegistry registry = nativeRegistry(dir);
        List<ToolInvocation> batch = List.of(
                edit("e1", "a.txt", "A0", "A1"),
                WriteBatchConcurrencyTest.invocation("w1", "write_file", "c.txt", "C-new\n"),
                edit("e2", "missing.txt", "x", "y"),
                WriteBatchConcurrencyTest.invocation("w2", "write_file", "d.txt", "D-new\n"));

        List<ToolExecutionResult> results = registry.executeTools(batch);

        assertEquals(4, results.size());
        List<String> expectedIds = List.of("e1", "w1", "e2", "w2");
        for (int i = 0; i < 4; i++) {
            ToolExecutionResult result = results.get(i);
            assertEquals(expectedIds.get(i), result.id(), "结果位置 " + i + " 必须保持原输入顺序");
            assertFalse(result.timedOut());
            if ("e2".equals(expectedIds.get(i))) {
                assertFalse(result.successful(), "编辑不存在的文件必须失败");
                assertTrue(result.result().contains("missing.txt"), result.result());
            } else {
                assertTrue(result.successful(), result.result());
            }
        }
        assertEquals("A1\n", Files.readString(dir.resolve("a.txt"), StandardCharsets.UTF_8));
        assertEquals("C-new\n", Files.readString(dir.resolve("c.txt"), StandardCharsets.UTF_8));
        assertEquals("D-new\n", Files.readString(dir.resolve("d.txt"), StandardCharsets.UTF_8));
        assertFalse(Files.exists(dir.resolve("missing.txt")));
    }

    @Test
    void preCancelledBatchFailsEveryCallWithoutTouchingFiles() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("pre-cancelled"));
        ToolRegistry registry = nativeRegistry(dir);
        List<ToolInvocation> batch = List.of(
                WriteBatchConcurrencyTest.invocation("w1", "write_file", "a.txt", "A"),
                WriteBatchConcurrencyTest.invocation("w2", "write_file", "b.txt", "B"),
                read("r1", "missing.txt"));
        ExecutorService runner = Executors.newSingleThreadExecutor();
        try {
            List<ToolExecutionResult> results = runner.submit(() -> {
                CancellationToken token = CancellationContext.startRun();
                try {
                    token.cancel();
                    return registry.executeTools(batch);
                } finally {
                    CancellationContext.clear(token);
                }
            }).get(10, TimeUnit.SECONDS);

            assertEquals(3, results.size(), "取消后也必须为每个调用返回对应结果");
            for (int i = 0; i < 3; i++) {
                ToolExecutionResult result = results.get(i);
                assertEquals(batch.get(i).id(), result.id());
                assertEquals(batch.get(i).name(), result.name());
                assertFalse(result.successful());
                assertFalse(result.timedOut());
                assertTrue(result.result().contains("用户取消"), result.result());
            }
            assertFalse(Files.exists(dir.resolve("a.txt")), "取消后不得写出文件");
            assertFalse(Files.exists(dir.resolve("b.txt")), "取消后不得写出文件");
        } finally {
            runner.shutdownNow();
        }
    }

    @Test
    void midBatchCancellationKeepsPositionsAndStopsRemainingTools() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("mid-cancelled"));
        for (int i = 1; i <= 4; i++) {
            Files.writeString(dir.resolve("f" + i + ".txt"), "content-" + i + "\n", StandardCharsets.UTF_8);
        }
        AtomicReference<CancellationToken> tokenRef = new AtomicReference<>();
        CountDownLatch allEntered = new CountDownLatch(4);
        CountDownLatch cancelled = new CountDownLatch(1);
        ToolRegistry registry = new ToolRegistry() {
            @Override
            public ToolOutput executeToolOutput(String name, String argumentsJson) {
                allEntered.countDown();
                awaitLatch(allEntered, 5);
                if (argumentsJson.contains("\"f1.txt\"")) {
                    CancellationToken token = tokenRef.get();
                    if (token != null) {
                        token.cancel();
                    }
                    cancelled.countDown();
                } else {
                    awaitLatch(cancelled, 5);
                }
                return super.executeToolOutput(name, argumentsJson);
            }
        };
        registry.setProjectPath(dir.toString());
        List<ToolInvocation> batch = List.of(
                read("r1", "f1.txt"), read("r2", "f2.txt"), read("r3", "f3.txt"), read("r4", "f4.txt"));
        ExecutorService runner = Executors.newSingleThreadExecutor();
        try {
            List<ToolExecutionResult> results = runner.submit(() -> {
                CancellationToken token = CancellationContext.startRun();
                tokenRef.set(token);
                try {
                    return registry.executeTools(batch);
                } finally {
                    CancellationContext.clear(token);
                }
            }).get(10, TimeUnit.SECONDS);

            assertEquals(4, results.size(), "中途取消不能丢结果或重复结果");
            for (int i = 0; i < 4; i++) {
                ToolExecutionResult result = results.get(i);
                assertEquals("r" + (i + 1), result.id(), "取消后结果位置仍需对应原输入");
                assertEquals("read_file", result.name());
                assertFalse(result.successful(), "取消后每个调用都应返回取消失败: " + result.result());
                assertFalse(result.timedOut());
                assertTrue(result.result().contains("用户取消"), result.result());
            }
        } finally {
            runner.shutdownNow();
        }
    }

    // ------------------------------------------------------------------ 浏览器批次与完整入口

    @Test
    void browserToolInBatchForcesWholeBatchSequential() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("browser"));
        AtomicInteger active = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        List<String> events = Collections.synchronizedList(new ArrayList<>());
        ToolRegistry registry = new ToolRegistry() {
            @Override
            public ToolOutput executeToolOutput(String name, String argumentsJson) {
                int current = active.incrementAndGet();
                peak.accumulateAndGet(current, Math::max);
                events.add("enter:" + name);
                try {
                    return ToolOutput.text("ok:" + name + ":" + argumentsJson);
                } finally {
                    events.add("exit:" + name);
                    active.decrementAndGet();
                }
            }
        };
        registry.setProjectPath(dir.toString());
        List<ToolInvocation> batch = List.of(
                read("r1", "a.txt"),
                new ToolInvocation("b1", "mcp__chrome-devtools__new_page", "{\"url\":\"http://example.test/\"}"),
                read("r2", "b.txt"));

        List<ToolExecutionResult> results = registry.executeTools(batch);

        assertEquals(3, results.size());
        for (int i = 0; i < 3; i++) {
            ToolExecutionResult result = results.get(i);
            assertEquals(batch.get(i).id(), result.id());
            assertTrue(result.successful(), result.result());
            assertEquals("ok:" + batch.get(i).name() + ":" + batch.get(i).argumentsJson(), result.result());
        }
        assertEquals(1, peak.get(), "含浏览器工具的批次必须整批串行");
        assertEquals(List.of(
                "enter:read_file", "exit:read_file",
                "enter:mcp__chrome-devtools__new_page", "exit:mcp__chrome-devtools__new_page",
                "enter:read_file", "exit:read_file"), events, "整批调用必须严格按输入顺序逐个执行");
    }

    @Test
    void fullPolicyEntryWithNativeRegistryKeepsParallelWriteSegment() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("policy-entry"));
        ToolRegistry registry = nativeRegistry(dir);
        assertEquals(ToolRegistry.class, registry.getClass(),
                "只有原生 ToolRegistry 才会被 isDefinitelyApprovalFree 判定为无需审批");
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("请分别写入六个独立文件");
        TurnToolPolicy.ToolExposure exposure = policy.expose(registry.getToolDefinitions());

        CountDownLatch bothInside = new CountDownLatch(2);
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        AtomicBoolean overlapped = new AtomicBoolean(false);
        WriteCoordinator.fileCriticalEntryProbe = target -> {
            int current = inside.incrementAndGet();
            peak.accumulateAndGet(current, Math::max);
            bothInside.countDown();
            try {
                if (bothInside.await(5, TimeUnit.SECONDS)) {
                    overlapped.set(true);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                inside.decrementAndGet();
            }
        };
        List<ToolInvocation> batch = new ArrayList<>();
        for (int i = 1; i <= 6; i++) {
            batch.add(WriteBatchConcurrencyTest.invocation(
                    "w" + i, "write_file", "file" + i + ".txt", "content-" + i + "\n"));
        }

        List<ToolExecutionResult> results = policy.execute(registry, batch, exposure);

        assertEquals(6, results.size());
        for (int i = 0; i < 6; i++) {
            ToolExecutionResult result = results.get(i);
            assertEquals("w" + (i + 1), result.id());
            assertTrue(result.successful(), result.result());
            assertEquals("文件已写入: file" + (i + 1) + ".txt", result.result());
            assertEquals("content-" + (i + 1) + "\n",
                    Files.readString(dir.resolve("file" + (i + 1) + ".txt"), StandardCharsets.UTF_8));
        }
        assertTrue(overlapped.get(), "完整策略入口调用原生 ToolRegistry 时，独立文件写入应能同时进入真实写入临界区");
        assertTrue(peak.get() >= 2 && peak.get() <= ToolRegistry.MAX_PARALLEL_TOOLS, "峰值=" + peak.get());
    }

    // ------------------------------------------------------------------ 审批

    @Test
    void hitlRejectedWritesCannotBypassApprovalAndLeaveFilesUntouched() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("hitl-reject"));
        Files.writeString(dir.resolve("a.txt"), "orig-a\n", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("b.txt"), "orig-b\n", StandardCharsets.UTF_8);
        StubHitlHandler handler = new StubHitlHandler(request -> ApprovalResult.reject("denied by test"));
        HitlToolRegistry registry = new HitlToolRegistry(handler);
        registry.setProjectPath(dir.toString());
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("请修改 a.txt 和 b.txt 并新建 c.txt");
        TurnToolPolicy.ToolExposure exposure = policy.expose(registry.getToolDefinitions());
        List<ToolInvocation> batch = List.of(
                edit("e1", "a.txt", "orig-a", "changed-a"),
                edit("e2", "b.txt", "orig-b", "changed-b"),
                WriteBatchConcurrencyTest.invocation("w1", "write_file", "c.txt", "new-c\n"));

        List<ToolExecutionResult> results = policy.execute(registry, batch, exposure);

        assertEquals(3, results.size());
        for (int i = 0; i < 3; i++) {
            ToolExecutionResult result = results.get(i);
            assertEquals(batch.get(i).id(), result.id(), "审批拒绝的结果位置必须保持原输入顺序");
            assertFalse(result.successful(), "被拒绝的写入不能成功");
            assertTrue(result.result().startsWith("[HITL] 操作已被拒绝"), result.result());
        }
        assertEquals(3, handler.requestCount(), "多文件批次中的每次写入都必须单独经过审批");
        assertEquals(List.of("edit_file", "edit_file", "write_file"), handler.requestedTools(),
                "审批必须按输入顺序逐个发生");
        assertEquals("orig-a\n", Files.readString(dir.resolve("a.txt"), StandardCharsets.UTF_8));
        assertEquals("orig-b\n", Files.readString(dir.resolve("b.txt"), StandardCharsets.UTF_8));
        assertFalse(Files.exists(dir.resolve("c.txt")), "拒绝后不得创建新文件");
    }

    @Test
    void hitlApprovedWritesStillAskForEachCallAndApplyInOrder() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("hitl-approve"));
        Files.writeString(dir.resolve("a.txt"), "orig-a\n", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("b.txt"), "orig-b\n", StandardCharsets.UTF_8);
        StubHitlHandler handler = new StubHitlHandler(request -> ApprovalResult.approve());
        HitlToolRegistry registry = new HitlToolRegistry(handler);
        registry.setProjectPath(dir.toString());
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("请修改 a.txt 和 b.txt 并新建 c.txt");
        TurnToolPolicy.ToolExposure exposure = policy.expose(registry.getToolDefinitions());
        List<ToolInvocation> batch = List.of(
                edit("e1", "a.txt", "orig-a", "changed-a"),
                edit("e2", "b.txt", "orig-b", "changed-b"),
                WriteBatchConcurrencyTest.invocation("w1", "write_file", "c.txt", "new-c\n"));

        List<ToolExecutionResult> results = policy.execute(registry, batch, exposure);

        assertEquals(3, results.size());
        for (int i = 0; i < 3; i++) {
            assertTrue(results.get(i).successful(), results.get(i).result());
            assertEquals(batch.get(i).id(), results.get(i).id());
        }
        assertEquals(3, handler.requestCount(), "即使审批处理器全部放行，每次写入也必须单独询问");
        assertEquals(List.of("edit_file", "edit_file", "write_file"), handler.requestedTools());
        assertEquals("changed-a\n", Files.readString(dir.resolve("a.txt"), StandardCharsets.UTF_8));
        assertEquals("changed-b\n", Files.readString(dir.resolve("b.txt"), StandardCharsets.UTF_8));
        assertEquals("new-c\n", Files.readString(dir.resolve("c.txt"), StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------ 网络策略与读取截断

    @Test
    void productionNetworkPolicyStillRejectsLoopbackForWebFetch() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("network-policy"));
        ToolRegistry registry = nativeRegistry(dir);

        String loopback = registry.executeTool("web_fetch", "{\"url\":\"http://127.0.0.1:1/never\"}");
        String localhost = registry.executeTool("web_fetch", "{\"url\":\"http://localhost:1/never\"}");

        assertTrue(loopback.startsWith("❌ 网络访问被拒绝"), loopback);
        assertTrue(loopback.contains("环回"), loopback);
        assertTrue(localhost.startsWith("❌ 网络访问被拒绝"), localhost);
        assertTrue(localhost.contains("localhost"), localhost);
    }

    @Test
    void rangedReadTruncatesAt2000LinesWhileUnrangedReadIsNotTruncated() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("read-range"));
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 2500; i++) {
            sb.append("line-").append(i).append('\n');
        }
        Files.writeString(dir.resolve("many-lines.txt"), sb.toString(), StandardCharsets.UTF_8);
        ToolRegistry registry = nativeRegistry(dir);

        ToolExecutionResult full = registry.executeTools(List.of(read("full", "many-lines.txt"))).get(0);
        assertTrue(full.successful(), full.result());
        assertEquals("文件内容:\n" + sb, full.result(), "未指定 offset/limit 时读取全文，不截断");
        assertFalse(full.result().contains("已截断"));

        ToolExecutionResult ranged = registry.executeTools(List.of(new ToolInvocation("range", "read_file",
                "{\"path\":\"many-lines.txt\",\"offset\":1,\"limit\":5000}"))).get(0);
        assertTrue(ranged.successful(), ranged.result());
        assertTrue(ranged.result().contains("lines 1-2000 of 2500"), ranged.result());
        assertTrue(ranged.result().contains("...(已截断，可用 offset=2001 继续读取)"), ranged.result());
    }

    // ------------------------------------------------------------------ 工具方法

    private static ToolRegistry nativeRegistry(Path dir) {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(dir.toString());
        return registry;
    }

    private static ToolInvocation read(String id, String path) {
        return new ToolInvocation(id, "read_file", "{\"path\":\"" + jsonText(path) + "\"}");
    }

    private static ToolInvocation edit(String id, String path, String oldText, String newText) {
        return new ToolInvocation(id, "edit_file",
                "{\"path\":\"" + jsonText(path) + "\",\"old_text\":\"" + jsonText(oldText)
                        + "\",\"new_text\":\"" + jsonText(newText) + "\"}");
    }

    private static String jsonText(String value) {
        return value.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }

    private static void awaitLatch(CountDownLatch latch, long seconds) {
        try {
            if (!latch.await(seconds, TimeUnit.SECONDS)) {
                throw new IllegalStateException("同步等待超时（" + seconds + "s）");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("同步等待被中断", interrupted);
        }
    }

    /** 可预设决策结果的 HitlHandler 替身，记录每次审批请求及顺序。 */
    private static final class StubHitlHandler implements HitlHandler {
        private final Function<ApprovalRequest, ApprovalResult> decision;
        private final List<ApprovalRequest> requests = Collections.synchronizedList(new ArrayList<>());
        private final List<String> requestedTools = Collections.synchronizedList(new ArrayList<>());
        private volatile boolean enabled = true;

        StubHitlHandler(Function<ApprovalRequest, ApprovalResult> decision) {
            this.decision = decision;
        }

        @Override
        public ApprovalResult requestApproval(ApprovalRequest request) {
            requests.add(request);
            requestedTools.add(request.toolName());
            return decision.apply(request);
        }

        @Override
        public boolean isEnabled() {
            return enabled;
        }

        @Override
        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        int requestCount() {
            return requests.size();
        }

        List<String> requestedTools() {
            return List.copyOf(requestedTools);
        }
    }
}
