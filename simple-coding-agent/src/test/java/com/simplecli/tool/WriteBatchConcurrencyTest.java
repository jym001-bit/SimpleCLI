package com.simplecli.tool;

import com.simplecli.core.ToolExecutionResult;
import com.simplecli.core.ToolInvocation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工具并发调度改造（docs/architecture/tool-concurrency-task.md 第 4 节）的并发验证测试。
 *
 * <p>同步点设在 {@link WriteCoordinator} 的真实写入临界区内部（文件锁已持有、写入体即将
 * 执行），不是提交线程或工具入口，因此绿色即代表两个文件真正同时落盘。所有等待都有界，
 * finally 中清理观察点，避免影响其他测试。</p>
 */
class WriteBatchConcurrencyTest {

    @AfterEach
    void clearProbes() {
        WriteCoordinator.fileCriticalEntryProbe = null;
        WriteCoordinator.fileCriticalExitProbe = null;
    }

    /**
     * 任务书核心验收：两个独立 write_file 同时进入真实写入临界区。阶段 A 基线
     * 的失败证据见 output/tool-concurrency/phase-a-exposing-test-red.log（峰值=1）。
     */
    @Test
    void twoWriteFilesOnDifferentFilesOverlapInsideRealWriteCriticalSection(@TempDir Path tempDir)
            throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("把 a.txt 和 b.txt 两个独立文件分别写入内容");
        TurnToolPolicy.ToolExposure exposure = policy.expose(registry.getToolDefinitions());

        CountDownLatch bothEntered = new CountDownLatch(2);
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger peakInside = new AtomicInteger();
        AtomicBoolean overlapped = new AtomicBoolean(false);
        Set<String> enteredFiles = ConcurrentHashMap.newKeySet();

        // 同步点：进入者先宣布到达再等对方；第二个进入者看到另一个线程仍在临界区内，
        // 即证明两个不同文件同时处于真实写入临界区。等待有界（10s，远小于批次 90s
        // 预算），基线上第一个写入等满 10s 超时后照常完成，不会死锁。
        WriteCoordinator.fileCriticalEntryProbe = target -> {
            int current = inside.incrementAndGet();
            peakInside.accumulateAndGet(current, Math::max);
            enteredFiles.add(target.getFileName().toString());
            bothEntered.countDown();
            try {
                if (bothEntered.await(10, TimeUnit.SECONDS)) {
                    overlapped.set(true);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                inside.decrementAndGet();
            }
        };

        List<ToolExecutionResult> results = policy.execute(registry, List.of(
                invocation("w1", "write_file", "a.txt", "alpha"),
                invocation("w2", "write_file", "b.txt", "beta")), exposure);

        assertEquals(2, results.size(), "每个调用恰好一项结果");
        for (ToolExecutionResult result : results) {
            assertTrue(result.successful(), result.result());
        }
        assertEquals("alpha", Files.readString(tempDir.resolve("a.txt"), StandardCharsets.UTF_8));
        assertEquals("beta", Files.readString(tempDir.resolve("b.txt"), StandardCharsets.UTF_8));
        assertEquals(Set.of("a.txt", "b.txt"), enteredFiles, "两个不同文件各自进入了临界区");
        assertTrue(overlapped.get(),
                "两个不同文件的 write_file 未同时进入真实写入临界区（峰值并发="
                        + peakInside.get() + "）");
        assertEquals(2, peakInside.get(), "临界区内并发峰值");
    }

    /**
     * 对照组：同一文件的两个 write_file 无论调度怎么改都必须在临界区内严格串行
     * （读-改-写不能丢更新），峰值并发为 1，后写的覆盖先写的。基线即应通过。
     */
    @Test
    void sameFileWritesStayStrictlySerialInsideCriticalSection(@TempDir Path tempDir) throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("把 a.txt 先后写入两段内容");
        TurnToolPolicy.ToolExposure exposure = policy.expose(registry.getToolDefinitions());

        AtomicInteger inside = new AtomicInteger();
        AtomicInteger peakInside = new AtomicInteger();
        WriteCoordinator.fileCriticalEntryProbe =
                target -> peakInside.accumulateAndGet(inside.incrementAndGet(), Math::max);
        WriteCoordinator.fileCriticalExitProbe = target -> inside.decrementAndGet();

        List<ToolExecutionResult> results = policy.execute(registry, List.of(
                invocation("w1", "write_file", "a.txt", "first"),
                invocation("w2", "write_file", "a.txt", "second")), exposure);

        assertEquals(2, results.size());
        for (ToolExecutionResult result : results) {
            assertTrue(result.successful(), result.result());
        }
        assertEquals("second", Files.readString(tempDir.resolve("a.txt"), StandardCharsets.UTF_8),
                "后写的必须覆盖先写的，证明按输入顺序完成");
        assertEquals(1, peakInside.get(), "同文件临界区最大并发必须为 1");
    }

    static ToolInvocation invocation(String id, String name, String path, String content) {
        return new ToolInvocation(id, name,
                "{\"path\":\"" + jsonText(path) + "\",\"content\":\"" + jsonText(content) + "\"}");
    }

    private static String jsonText(String value) {
        return value.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }
}
