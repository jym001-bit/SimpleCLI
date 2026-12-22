package com.simplecli.tool;

import com.simplecli.core.ToolExecutionResult;
import com.simplecli.core.ToolInvocation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 任务书第 6 节的离线性能对照入口。默认跳过（普通回归不受影响），运行方式：
 *
 * <pre>
 * mvn test -Dtest=ToolConcurrencyBenchmarkTest -DskipTests=false \
 *   -Dsurefire.failIfNoSpecifiedTests=false \
 *   -Dsimplecli.tool.benchmark=true \
 *   -Dsimplecli.tool.benchmark.impl=baseline \
 *   -Dsimplecli.tool.benchmark.out=D:/pailcli/simplecli-main/output/tool-concurrency/samples
 * </pre>
 *
 * <p>四个场景各预热 5 轮、实测 30 轮，记录全部样本（毫秒）到 CSV；文件初始化与恢复
 * 在计时区间外，每轮结束后核对最终内容；临界区并发峰值用 WriteCoordinator 的观察点
 * 统计（只对写入生效）。不把任何耗时阈值设成硬断言，只断言内容正确与零错误。</p>
 */
class ToolConcurrencyBenchmarkTest {
    /** 样本填充内容：约 1KB 的真实文本，避免空文件写入变成纯元数据操作。 */
    private static final String CONTENT = "SimpleCLI tool concurrency benchmark sample line.\n".repeat(20);

    private static final int WARMUP_ROUNDS = 5;
    private static final int MEASURED_ROUNDS = 30;

    private static final String IMPL = System.getProperty("simplecli.tool.benchmark.impl", "current");

    @AfterEach
    void clearProbes() {
        WriteCoordinator.fileCriticalEntryProbe = null;
        WriteCoordinator.fileCriticalExitProbe = null;
    }

    @Test
    void scenario1TwentyIndependentFileWrites(@TempDir Path tempDir) throws Exception {
        requireBenchmarkMode();

        List<ToolInvocation> batch = new ArrayList<>();
        for (int i = 1; i <= 20; i++) {
            batch.add(WriteBatchConcurrencyTest.invocation(
                    "w" + i, "write_file", "file" + i + ".txt", CONTENT));
        }

        Stats stats = measure("independentWrites", tempDir, batch,
                () -> deleteAll(tempDir, 1, 20, "file", ".txt"),
                () -> {
                    for (int i = 1; i <= 20; i++) {
                        expect(CONTENT, Files.readString(tempDir.resolve("file" + i + ".txt"),
                                StandardCharsets.UTF_8), "file" + i + ".txt");
                    }
                });

        report("independentWrites", stats);
        assertEquals(0, stats.errors, "写入不允许失败");
        assertEquals(20, stats.invocationCount, "每个调用恰好一项结果");
    }

    @Test
    void scenario2SameFileTwentySequentialEdits(@TempDir Path tempDir) throws Exception {
        requireBenchmarkMode();

        List<ToolInvocation> batch = new ArrayList<>();
        for (int i = 1; i <= 20; i++) {
            batch.add(edit("e" + i, "chain.txt", "counter=" + (i - 1), "counter=" + i));
        }

        Stats stats = measure("sameFileEdits", tempDir, batch,
                () -> writeQuietly(tempDir.resolve("chain.txt"), "counter=0\n"),
                () -> expect("counter=20\n",
                        Files.readString(tempDir.resolve("chain.txt"), StandardCharsets.UTF_8),
                        "chain.txt 最终内容必须是第 20 次编辑的结果"));

        report("sameFileEdits", stats);
        assertEquals(0, stats.errors, "顺序编辑链不允许失败（乱序会直接表现为匹配失败）");
        assertEquals(20, stats.invocationCount, "每个调用恰好一项结果");
    }

    @Test
    void scenario3FiveFilesFourInterleavedEditsEach(@TempDir Path tempDir) throws Exception {
        requireBenchmarkMode();

        List<ToolInvocation> batch = new ArrayList<>();
        for (int round = 1; round <= 4; round++) {
            for (int file = 1; file <= 5; file++) {
                String name = "f" + file + ".txt";
                batch.add(edit("e" + round + "-" + file, name,
                        "step=" + (round - 1), "step=" + round));
            }
        }

        Stats stats = measure("fiveFilesFourEdits", tempDir, batch,
                () -> {
                    for (int file = 1; file <= 5; file++) {
                        writeQuietly(tempDir.resolve("f" + file + ".txt"), "step=0\n");
                    }
                },
                () -> {
                    for (int file = 1; file <= 5; file++) {
                        expect("step=4\n",
                                Files.readString(tempDir.resolve("f" + file + ".txt"),
                                        StandardCharsets.UTF_8),
                                "f" + file + ".txt");
                    }
                });

        report("fiveFilesFourEdits", stats);
        assertEquals(0, stats.errors, "每个文件内的 4 次编辑必须按输入顺序成功");
        assertEquals(20, stats.invocationCount, "每个调用恰好一项结果");
    }

    /**
     * 读写混合 + 串行屏障：任务书第 2 节的示例形态——先两读、两个文件各一次编辑、
     * 同文件第二次编辑、命令屏障、最后一读。命令必须等全部写入结束，最后一读必须
     * 等命令结束。
     */
    @Test
    void scenario4MixedReadsWritesWithSerialBarrier(@TempDir Path tempDir) throws Exception {
        requireBenchmarkMode();

        writeQuietly(tempDir.resolve("r1.txt"), "read target one\n");
        writeQuietly(tempDir.resolve("r2.txt"), "read target two\n");
        writeQuietly(tempDir.resolve("r3.txt"), "read target three\n");

        List<ToolInvocation> batch = List.of(
                new ToolInvocation("r1", "read_file", "{\"path\":\"r1.txt\"}"),
                new ToolInvocation("r2", "read_file", "{\"path\":\"r2.txt\"}"),
                edit("a1", "w1.txt", "step=0", "step=1"),
                edit("b1", "w2.txt", "step=0", "step=1"),
                edit("a2", "w1.txt", "step=1", "step=2"),
                new ToolInvocation("cmd", "execute_command", "{\"command\":\"echo simplecli-benchmark\"}"),
                new ToolInvocation("r3", "read_file", "{\"path\":\"r3.txt\"}"));

        Stats stats = measure("mixedReadWriteBarrier", tempDir, new ArrayList<>(batch),
                () -> {
                    writeQuietly(tempDir.resolve("w1.txt"), "step=0\n");
                    writeQuietly(tempDir.resolve("w2.txt"), "step=0\n");
                },
                () -> {
                    expect("step=2\n",
                            Files.readString(tempDir.resolve("w1.txt"), StandardCharsets.UTF_8),
                            "w1.txt 应完成两次顺序编辑");
                    expect("step=1\n",
                            Files.readString(tempDir.resolve("w2.txt"), StandardCharsets.UTF_8),
                            "w2.txt");
                });

        report("mixedReadWriteBarrier", stats);
        assertEquals(0, stats.errors, "混合批次不允许失败");
        assertEquals(7, stats.invocationCount, "每个调用恰好一项结果");
    }

    // ------------------------------------------------------------------ 驱动

    private static void requireBenchmarkMode() {
        assumeTrue(Boolean.getBoolean("simplecli.tool.benchmark"),
                "性能对照需要 -Dsimplecli.tool.benchmark=true");
    }

    /**
     * 驱动一个场景：初始化与核对在计时区间外；观察点只做计数，不加延迟。
     */
    private Stats measure(String scenario, Path tempDir, List<ToolInvocation> batch,
                          ThrowingRunnable reset, ThrowingRunnable verify) throws IOException {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("把样本文件分别读写好");
        TurnToolPolicy.ToolExposure exposure = policy.expose(registry.getToolDefinitions());

        AtomicInteger inside = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        WriteCoordinator.fileCriticalEntryProbe =
                target -> peak.accumulateAndGet(inside.incrementAndGet(), Math::max);
        WriteCoordinator.fileCriticalExitProbe = target -> inside.decrementAndGet();

        Stats stats = new Stats();
        stats.invocationCount = batch.size();
        try {
            for (int round = 0; round < WARMUP_ROUNDS + MEASURED_ROUNDS; round++) {
                reset.run();
                long startedAt = System.nanoTime();
                List<ToolExecutionResult> results = policy.execute(registry, batch, exposure);
                long elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000L;
                verify.run();
                for (ToolExecutionResult result : results) {
                    if (!result.successful()) {
                        stats.errors++;
                    }
                }
                if (round >= WARMUP_ROUNDS) {
                    stats.samples.add(elapsedMillis);
                }
            }
        } finally {
            WriteCoordinator.fileCriticalEntryProbe = null;
            WriteCoordinator.fileCriticalExitProbe = null;
        }
        stats.peakInside = peak.get();
        writeSamples(scenario, stats);
        return stats;
    }

    private void report(String scenario, Stats stats) {
        System.out.printf("[tool-benchmark] impl=%s scenario=%s samples=%d median=%dms p95=%dms peakInside=%d errors=%d%n",
                IMPL, scenario, stats.samples.size(), stats.median(), stats.p95(), stats.peakInside, stats.errors);
    }

    private void writeSamples(String scenario, Stats stats) throws IOException {
        Path outDir = Path.of(System.getProperty("simplecli.tool.benchmark.out",
                "target/tool-concurrency-samples"));
        Files.createDirectories(outDir);
        Path file = outDir.resolve(IMPL + "-" + scenario + ".csv");
        List<String> lines = new ArrayList<>();
        lines.add("# samplesMillis,peakInside=" + stats.peakInside + ",errors=" + stats.errors);
        for (Long millis : stats.samples) {
            lines.add(String.valueOf(millis));
        }
        Files.write(file, lines, StandardCharsets.UTF_8);
    }

    private static ToolInvocation edit(String id, String path, String oldText, String newText) {
        return new ToolInvocation(id, "edit_file",
                "{\"path\":\"" + path + "\",\"old_text\":\"" + oldText + "\",\"new_text\":\"" + newText + "\"}");
    }

    private static void deleteAll(Path dir, int from, int to, String prefix, String suffix) {
        for (int i = from; i <= to; i++) {
            try {
                Files.deleteIfExists(dir.resolve(prefix + i + suffix));
            } catch (IOException ignored) {
                // 计时区间外的清理失败会让下一轮的核对暴露出来
            }
        }
    }

    private static void writeQuietly(Path file, String content) {
        try {
            Files.writeString(file, content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("样本初始化失败: " + file, e);
        }
    }

    private static void expect(String expected, String actual, String what) {
        assertTrue(expected.equals(actual),
                what + " 期望 <" + expected + "> 实际 <" + actual + ">");
    }

    /** 场景的初始化与核对都可能在计时区间外抛 IOException。 */
    private interface ThrowingRunnable {
        void run() throws IOException;
    }

    private static final class Stats {
        final List<Long> samples = new ArrayList<>();
        int errors;
        int peakInside;
        int invocationCount;

        long median() {
            List<Long> sorted = samples.stream().sorted().toList();
            int n = sorted.size();
            return n % 2 == 1 ? sorted.get(n / 2) : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
        }

        long p95() {
            List<Long> sorted = samples.stream().sorted().toList();
            int rank = (int) Math.ceil(0.95 * sorted.size());
            return sorted.get(Math.min(rank, sorted.size()) - 1);
        }
    }
}
