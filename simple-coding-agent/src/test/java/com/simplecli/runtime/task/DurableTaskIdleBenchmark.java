package com.simplecli.runtime.task;

import com.simplecli.agent.ExecutionOutcome;
import com.sun.management.OperatingSystemMXBean;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 独立的空闲等待性能实验入口（不属于 surefire 常规用例，类名不以 Test 结尾）。
 * 同一台机器、同一 JDK、独立临时 SQLite 空库、干净临时项目根：
 * - 1/4 个 Worker 先预热，再采集 5 个 5 秒窗口的空领取、准入（待恢复目录）检查次数和空闲 CPU 时间；
 * - 单独采样本地入队和跨实例入队到任务开始执行的延迟，输出中位数和 P95。
 *
 * 用法：java -cp <classes+test-classes+deps> com.simplecli.runtime.task.DurableTaskIdleBenchmark <before|after> <outDir>
 */
public final class DurableTaskIdleBenchmark {
    private static final long WINDOW_MS = 5_000L;
    private static final int WINDOW_COUNT = 5;
    private static final long WARMUP_MS = 5_000L;
    private static final int LOCAL_LATENCY_SAMPLES = 30;
    private static final int CROSS_LATENCY_SAMPLES = 15;
    private static final long SETTLE_MS = 120L;

    private DurableTaskIdleBenchmark() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("用法: DurableTaskIdleBenchmark <label> <outDir>");
            System.exit(2);
        }
        String label = args[0];
        Path outDir = Path.of(args[1]).toAbsolutePath().normalize();
        Files.createDirectories(outDir);
        Path tempRoot = Files.createTempDirectory("simplecli-idle-bench-");
        try {
            StringBuilder summary = new StringBuilder();
            summary.append("label=").append(label).append('\n')
                    .append("time=").append(Instant.now()).append('\n')
                    .append("java=").append(System.getProperty("java.version")).append('\n')
                    .append("os=").append(System.getProperty("os.name")).append(' ')
                    .append(System.getProperty("os.version")).append('\n')
                    .append("cpus=").append(Runtime.getRuntime().availableProcessors()).append('\n');

            List<String> idleLines = new ArrayList<>();
            idleLines.add("window,workers,actualMs,claimAttempts,emptyClaims,admissionChecks,"
                    + "permitGrants,permitCloses,workerCpuMs,processCpuMs");
            List<String> latencyLines = new ArrayList<>();
            latencyLines.add("workers,mode,index,latencyMs");
            List<String> latencySummaryLines = new ArrayList<>();
            latencySummaryLines.add("workers,mode,samples,medianMs,p95Ms,minMs,maxMs,meanMs");

            for (int workers : new int[]{1, 4}) {
                Path project = Files.createDirectories(tempRoot.resolve("project-" + workers + "w"));
                Path db = tempRoot.resolve("idle-" + workers + "w.db");
                runIdleWindows(label, workers, project, db, idleLines, summary);

                for (boolean cross : new boolean[]{false, true}) {
                    int samples = cross ? CROSS_LATENCY_SAMPLES : LOCAL_LATENCY_SAMPLES;
                    List<Double> latencies = measureLatency(label, workers, cross, samples,
                            tempRoot.resolve("latency-" + workers + "w-" + (cross ? "cross" : "local")
                                    + "-" + System.nanoTime()), project, latencyLines);
                    String stats = summarize(workers, cross ? "cross-instance" : "local", latencies);
                    latencySummaryLines.add(stats);
                    summary.append("latency ").append(cross ? "cross-instance" : "local")
                            .append(" workers=").append(workers).append(' ').append(stats).append('\n');
                }
            }

            Path idleCsv = outDir.resolve("perf-idle-" + label + ".csv");
            Path latencyCsv = outDir.resolve("perf-latency-raw-" + label + ".csv");
            Path latencySummaryCsv = outDir.resolve("perf-latency-summary-" + label + ".csv");
            Path summaryTxt = outDir.resolve("perf-summary-" + label + ".txt");
            Files.write(idleCsv, (String.join("\n", idleLines) + "\n").getBytes(StandardCharsets.UTF_8));
            Files.write(latencyCsv, (String.join("\n", latencyLines) + "\n").getBytes(StandardCharsets.UTF_8));
            Files.write(latencySummaryCsv,
                    (String.join("\n", latencySummaryLines) + "\n").getBytes(StandardCharsets.UTF_8));
            Files.writeString(summaryTxt, summary.toString(), StandardCharsets.UTF_8);
            System.out.print(summary);
            System.out.println("wrote " + idleCsv);
            System.out.println("wrote " + latencyCsv);
            System.out.println("wrote " + latencySummaryCsv);
        } finally {
            deleteQuietly(tempRoot);
        }
    }

    private static void runIdleWindows(String label, int workers, Path project, Path db,
                                       List<String> lines, StringBuilder summary) throws Exception {
        ThreadMXBean threadBean = ManagementFactory.getThreadMXBean();
        OperatingSystemMXBean osBean = ManagementFactory.getOperatingSystemMXBean()
                instanceof OperatingSystemMXBean bean ? bean : null;
        try (DurableTaskManager manager = new DurableTaskManager(db,
                prompt -> ExecutionOutcome.completed("idle:" + prompt), workers)) {
            manager.setWorkspaceRoot(project);
            manager.start();
            Thread.sleep(WARMUP_MS);

            // 预热窗口只用于确认线程已启动并进入稳定状态，不写入采集结果。
            for (int window = 0; window < WINDOW_COUNT; window++) {
                long startNanos = System.nanoTime();
                long claimStart = manager.claimAttemptCount();
                long emptyStart = manager.emptyClaimCount();
                long checkStart = manager.workspaceAdmissionCheckCount();
                long grantStart = manager.permitGrantCount();
                long closeStart = manager.permitCloseCount();
                long workerCpuStart = workerCpuNanos(threadBean);
                long processCpuStart = processCpuNanos(osBean);
                Thread.sleep(WINDOW_MS);
                long actualNanos = System.nanoTime() - startNanos;
                long workerCpuDelta = workerCpuNanos(threadBean) - workerCpuStart;
                long processCpuDelta = processCpuNanos(osBean) - processCpuStart;
                long claimDelta = manager.claimAttemptCount() - claimStart;
                long emptyDelta = manager.emptyClaimCount() - emptyStart;
                long checkDelta = manager.workspaceAdmissionCheckCount() - checkStart;
                long grantDelta = manager.permitGrantCount() - grantStart;
                long closeDelta = manager.permitCloseCount() - closeStart;
                lines.add(String.format(Locale.ROOT, "%d,%d,%.1f,%d,%d,%d,%d,%d,%.3f,%.3f",
                        window + 1, workers, actualNanos / 1_000_000.0,
                        claimDelta, emptyDelta, checkDelta, grantDelta, closeDelta,
                        workerCpuDelta < 0 ? -1.0 : workerCpuDelta / 1_000_000.0,
                        processCpuDelta < 0 ? -1.0 : processCpuDelta / 1_000_000.0));
            }
            summary.append("idle workers=").append(workers)
                    .append(" warmupMs=").append(WARMUP_MS)
                    .append(" windowMs=").append(WINDOW_MS)
                    .append(" windows=").append(WINDOW_COUNT)
                    .append(" (raw: perf-idle-").append(label).append(".csv)").append('\n');
        }
    }

    private static final class Probe {
        final CountDownLatch started = new CountDownLatch(1);
        volatile long startedNanos;
    }

    private static List<Double> measureLatency(String label, int workers, boolean crossInstance,
                                               int samples, Path db, Path project,
                                               List<String> rawLines) throws Exception {
        AtomicReference<Probe> current = new AtomicReference<>();
        AtomicReference<Integer> executions = new AtomicReference<>(0);
        DurableTaskManager manager = new DurableTaskManager(db, prompt -> {
            Probe probe = current.get();
            if (probe != null) {
                probe.startedNanos = System.nanoTime();
                probe.started.countDown();
            }
            executions.updateAndGet(value -> value + 1);
            return ExecutionOutcome.completed("latency:" + prompt);
        }, workers);
        manager.setWorkspaceRoot(project);
        manager.start();
        DurableTaskManager second = crossInstance
                ? new DurableTaskManager(db, prompt -> ExecutionOutcome.completed("unused"), 1)
                : null;
        try {
            Thread.sleep(500L);
            List<Double> latencies = new ArrayList<>();
            for (int i = 0; i < samples; i++) {
                Probe probe = new Probe();
                current.set(probe);
                long t0 = System.nanoTime();
                DurableTask task = crossInstance
                        ? second.enqueue("cross-" + i)
                        : manager.enqueue("local-" + i);
                if (!probe.started.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("任务未在 5 秒内开始执行: " + task.id());
                }
                double latencyMs = (probe.startedNanos - t0) / 1_000_000.0;
                latencies.add(latencyMs);
                rawLines.add(String.format(Locale.ROOT, "%d,%s,%d,%.4f",
                        workers, crossInstance ? "cross-instance" : "local", i + 1, latencyMs));
                waitTerminal(manager, task.id());
                Thread.sleep(SETTLE_MS);
            }
            return latencies;
        } finally {
            if (second != null) {
                second.close();
            }
            manager.close();
        }
    }

    private static void waitTerminal(DurableTaskManager manager, String id) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            DurableTask task = manager.find(id).orElse(null);
            if (task != null && task.terminal()) {
                return;
            }
            Thread.sleep(2L);
        }
        throw new IllegalStateException("任务未进入终态: " + id);
    }

    private static String summarize(int workers, String mode, List<Double> samples) {
        double[] sorted = samples.stream().mapToDouble(Double::doubleValue).toArray();
        Arrays.sort(sorted);
        double median = sorted.length % 2 == 1
                ? sorted[sorted.length / 2]
                : (sorted[sorted.length / 2 - 1] + sorted[sorted.length / 2]) / 2.0;
        int p95Index = Math.max(0, (int) Math.ceil(0.95 * sorted.length) - 1);
        double p95 = sorted[p95Index];
        double mean = Arrays.stream(sorted).average().orElse(0.0);
        return String.format(Locale.ROOT, "%d,%s,%d,%.4f,%.4f,%.4f,%.4f,%.4f",
                workers, mode, samples.size(), median, p95, sorted[0], sorted[sorted.length - 1], mean);
    }

    private static long workerCpuNanos(ThreadMXBean bean) {
        if (!bean.isThreadCpuTimeSupported()) {
            return -1L;
        }
        long sum = 0L;
        boolean any = false;
        for (ThreadInfo info : bean.getThreadInfo(bean.getAllThreadIds(), 0)) {
            if (info == null) {
                continue;
            }
            String name = info.getThreadName();
            if (name != null && name.startsWith("simplecli-task-worker")) {
                long cpu = bean.getThreadCpuTime(info.getThreadId());
                if (cpu >= 0) {
                    sum += cpu;
                    any = true;
                }
            }
        }
        return any ? sum : -1L;
    }

    private static long processCpuNanos(OperatingSystemMXBean bean) {
        if (bean == null) {
            return -1L;
        }
        try {
            return bean.getProcessCpuTime();
        } catch (RuntimeException unsupported) {
            return -1L;
        }
    }

    private static void deleteQuietly(Path root) {
        try (var walk = Files.walk(root)) {
            for (Path path : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (IOException ignored) {
        }
    }
}
