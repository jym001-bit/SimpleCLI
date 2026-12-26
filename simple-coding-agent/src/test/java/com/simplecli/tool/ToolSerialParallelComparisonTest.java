package com.simplecli.tool;

import com.simplecli.core.ToolExecutionResult;
import com.simplecli.core.ToolInvocation;
import com.simplecli.web.NetworkPolicy;
import com.simplecli.web.SearchProvider;
import com.simplecli.web.SearchResult;
import com.simplecli.web.WebFetcher;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * SimpleCLI 工具并行调度专项对照测试：逐场景比较 A 组（原生 {@link ToolRegistry#executeSerially}）
 * 与 B 组（同一原生实例的 {@link ToolRegistry#executeTools}）。
 *
 * <p>默认跳过，普通单测不会启动耗时基准。运行方式（仓库根目录，按模块分批）：</p>
 *
 * <pre>
 * mvn -pl simple-coding-agent -am "-Dtest=ToolSerialParallelComparisonTest" \
 *   "-Dsurefire.failIfNoSpecifiedTests=false" "-DskipTests=false" \
 *   "-Dsimplecli.tool.comparison=true" \
 *   "-Dsimplecli.tool.comparison.scenarios=W1,W2,W3,M1,R1,R2" \
 *   "-Dsimplecli.tool.comparison.run-id=main-w1m1" \
 *   "-Dsimplecli.tool.comparison.out=D:/pailcli/simplecli-main/output/tool-parallel-comparison/samples"
 * </pre>
 *
 * <p>属性：{@code simplecli.tool.comparison=true} 开启；{@code ...scenarios} 选择场景（逗号分隔）；
 * {@code ...blocks} 区块顺序（默认 ABBA，四个字母、两个 A 两个 B）；{@code ...run-id} 输出文件名前缀；
 * {@code ...out} 输出目录；{@code ...probe=true} 只跑独立的并发探针验证；{@code ...warmup}/{@code ...rounds}
 * 默认 5/30，正式数据不要覆盖。</p>
 *
 * <p>计时边界：每批只把 {@code executeSerially}/{@code executeTools} 的调用包在
 * {@code System.nanoTime()} 之间；文件准备、参数构造、结果校验和 CSV 写入都在计时之外。
 * 计时运行不安装任何探针（N1 服务端的请求计数/峰值统计对两组一致）；探针只存在于独立的
 * probe 运行。所有写入、命令和本地 HTTP 服务都只使用 JUnit 临时目录与 127.0.0.1 回环端口。</p>
 */
class ToolSerialParallelComparisonTest {
    private static final String MODE_SERIAL = "serial";
    private static final String MODE_SCHEDULER = "scheduler";

    private static final String SAMPLE_HEADER =
            "run_id,scenario,params,mode,block,round,warmup,elapsed_ns,calls,errors,valid,block_order,timed_out";
    private static final String PROBE_HEADER =
            "run_id,scenario,params,mode,scope,calls,max_concurrency,per_file_max_writes,pool_capacity,"
                    + "server_requests,server_peak,returned_chars_min,returned_chars_max,truncated_count,"
                    + "order_events,valid,notes";

    private static final String R2_ALPHA =
            "package demo;\n\npublic class Alpha {\n    // NEEDLE_ALPHA appears here\n}\n";
    private static final String R2_GAMMA =
            "package demo;\n\npublic class Gamma {\n    // filler line\n    String mark = \"NEEDLE_ALPHA\";\n}\n";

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

    // ------------------------------------------------------------------ 场景

    @Test
    void w1TwentyIndependentWrites() throws Exception {
        requireScenario("W1");
        Path dir = tempDir.resolve("w1");
        Fixture fixture = w1Fixture(dir);
        ToolRegistry registry = newNativeRegistry(dir);
        runCase(new ScenarioCase("W1", "files=20", registry, fixture.batch, fixture.reset, fixture.verifier, null),
                samplesFile());
    }

    @Test
    void w2SameFileTwentySequentialEdits() throws Exception {
        requireScenario("W2");
        Path dir = tempDir.resolve("w2");
        Fixture fixture = w2Fixture(dir);
        ToolRegistry registry = newNativeRegistry(dir);
        runCase(new ScenarioCase("W2", "edits=20;same_file=1", registry, fixture.batch, fixture.reset,
                fixture.verifier, null), samplesFile());
    }

    @Test
    void w3FiveFilesFourInterleavedEditsEach() throws Exception {
        requireScenario("W3");
        Path dir = tempDir.resolve("w3");
        Fixture fixture = w3Fixture(dir);
        ToolRegistry registry = newNativeRegistry(dir);
        runCase(new ScenarioCase("W3", "files=5;edits_per_file=4", registry, fixture.batch, fixture.reset,
                fixture.verifier, null), samplesFile());
    }

    @Test
    void m1MixedReadsWritesWithSerialCommandBarrier() throws Exception {
        requireScenario("M1");
        Path dir = tempDir.resolve("m1");
        Fixture fixture = m1Fixture(dir);
        ToolRegistry registry = newNativeRegistry(dir);
        runCase(new ScenarioCase("M1", "reads=3;writes=3;commands=1", registry, fixture.batch, fixture.reset,
                fixture.verifier, null), samplesFile());
    }

    @Test
    void r1IndependentReads() throws Exception {
        requireScenario("R1");
        int[] counts = {4, 8, 20};
        int[] sizes = {4 * 1024, 256 * 1024};
        for (int count : counts) {
            for (int size : sizes) {
                String sizeLabel = size == 4096 ? "4KiB" : "256KiB";
                Path dir = tempDir.resolve("r1-" + count + "-" + sizeLabel);
                R1Fixture fixture = createR1Fixture(dir, count, size);
                ToolRegistry registry = newNativeRegistry(dir);
                runCase(new ScenarioCase("R1", "files=" + count + ";size=" + sizeLabel, registry,
                        fixture.batch(), () -> { }, r1Verifier(fixture), null), samplesFile());
            }
        }
    }

    @Test
    void r2ReadOnlyToolMix() throws Exception {
        requireScenario("R2");
        Path dir = tempDir.resolve("r2");
        List<ToolInvocation> batch = createR2Fixture(dir);
        ToolRegistry registry = newNativeRegistry(dir);
        runCase(new ScenarioCase("R2", "read=1;list=1;glob=1;grep=1", registry, batch, () -> { },
                (results, check, serialMode) -> verifyR2(results, check), null), samplesFile());
    }

    @Test
    void n1SimulatedHttpFetches() throws Exception {
        requireScenario("N1");
        Path dir = tempDir.resolve("n1");
        Files.createDirectories(dir);
        try (LocalHttpFixture server = new LocalHttpFixture()) {
            ToolRegistry registry = newFetchRegistry(dir, server);
            for (String combo : n1Combos()) {
                int requests = comboRequests(combo);
                int delay = comboDelay(combo);
                List<ToolInvocation> batch = fetchBatch(server, requests, delay);
                ScenarioCase scenarioCase = new ScenarioCase("N1", "requests=" + requests + ";delay_ms=" + delay,
                        registry, batch, server::resetForBatch,
                        (results, check, serialMode) -> verifyN1(results, requests, delay, server, serialMode, check),
                        null);
                runCase(scenarioCase, samplesFile());
            }
        }
    }

    /**
     * 独立探针验证运行：不参与计时，只为每个场景与参数组合记录最大同时执行数、每文件最大写入数、
     * 开始/结束顺序、以及需要拆开报告的写入临界区峰值和线程池容量。探针在 finally 中恢复。
     */
    @Test
    void probeObservations() throws Exception {
        assumeTrue(comparisonEnabled() && probeMode(),
                "探针验证运行需要 -Dsimplecli.tool.comparison=true -Dsimplecli.tool.comparison.probe=true");
        String runId = runId();
        Path probesFile = outputDir().resolve(runId + "-probes.csv");
        Set<String> selected = selectedScenarios();

        if (selected.contains("W1")) {
            Path dir = tempDir.resolve("probe-w1");
            probeWrites(probesFile, runId, "W1", "files=20", dir, w1Fixture(dir),
                    ToolRegistry.MAX_PARALLEL_TOOLS, false, "");
        }
        if (selected.contains("W2")) {
            Path dir = tempDir.resolve("probe-w2");
            probeWrites(probesFile, runId, "W2", "edits=20;same_file=1", dir, w2Fixture(dir),
                    0, false, "single_resource_write_segment_uses_executeSerially");
        }
        if (selected.contains("W3")) {
            Path dir = tempDir.resolve("probe-w3");
            probeWrites(probesFile, runId, "W3", "files=5;edits_per_file=4", dir, w3Fixture(dir),
                    ToolRegistry.MAX_PARALLEL_TOOLS, false, "");
        }
        if (selected.contains("M1")) {
            Path dir = tempDir.resolve("probe-m1");
            probeWrites(probesFile, runId, "M1", "reads=3;writes=3;commands=1", dir, m1Fixture(dir),
                    3, true, "write_pool_capacity=min(3;4)=3;read_pool_capacity=min(2;4)=2");
            probeM1Ordering(probesFile, runId, tempDir.resolve("probe-m1-order"));
        }
        if (selected.contains("R1")) {
            probeR1(probesFile, runId);
        }
        if (selected.contains("R2")) {
            probeR2(probesFile, runId);
        }
        if (selected.contains("N1")) {
            probeN1(probesFile, runId);
        }
        System.out.printf("[tool-comparison][probe] run=%s file=%s%n", runId, probesFile);
    }

    // ------------------------------------------------------------------ 驱动

    private void runCase(ScenarioCase c, Path samplesFile) throws Exception {
        String runId = runId();
        String blockOrders = blockOrders();
        int warmupRounds = warmupRounds();
        int measuredRounds = measuredRounds();
        List<String> pending = new ArrayList<>();
        int invalidRows = 0;
        int totalRows = 0;
        try {
            for (int blockIndex = 0; blockIndex < blockOrders.length(); blockIndex++) {
                char order = blockOrders.charAt(blockIndex);
                boolean serialMode = order == 'A';
                String mode = serialMode ? MODE_SERIAL : MODE_SCHEDULER;
                long blockMinNs = Long.MAX_VALUE;
                long blockMaxNs = 0L;
                int blockInvalid = 0;
                for (int round = 0; round < warmupRounds + measuredRounds; round++) {
                    boolean warmup = round < warmupRounds;
                    c.reset.run();
                    long elapsedNs;
                    List<ToolExecutionResult> results = List.of();
                    Throwable thrown = null;
                    long started = System.nanoTime();
                    try {
                        results = serialMode
                                ? c.registry.executeSerially(c.batch)
                                : c.registry.executeTools(c.batch);
                    } catch (Throwable t) {
                        thrown = t;
                    } finally {
                        elapsedNs = System.nanoTime() - started;
                    }
                    BatchCheck check = new BatchCheck();
                    if (thrown != null) {
                        check.fail("unexpected exception: " + thrown);
                    } else {
                        checkBaseResults(c.batch, results, check);
                        try {
                            c.verifier.verify(results, check, serialMode);
                        } catch (Throwable t) {
                            check.fail("verifier exception: " + t);
                        }
                    }
                    boolean valid = check.errors == 0;
                    if (!valid) {
                        invalidRows++;
                        blockInvalid++;
                        System.out.printf("[tool-comparison][INVALID] run=%s scenario=%s params=%s mode=%s block=%d round=%d problems=%s%n",
                                runId, c.scenario, c.params, mode, blockIndex, round, check.problems);
                    }
                    totalRows++;
                    if (elapsedNs < blockMinNs) blockMinNs = elapsedNs;
                    if (elapsedNs > blockMaxNs) blockMaxNs = elapsedNs;
                    pending.add(sampleRow(runId, c.scenario, c.params, mode, blockIndex, round, warmup,
                            elapsedNs, c.batch.size(), check.errors, valid, order, check.timedOut));
                }
                appendRows(samplesFile, SAMPLE_HEADER, pending);
                pending.clear();
                System.out.printf("[tool-comparison] run=%s scenario=%s params=%s mode=%s block=%d order=%c done minNs=%d maxNs=%d invalid=%d%n",
                        runId, c.scenario, c.params, mode, blockIndex, order, blockMinNs, blockMaxNs, blockInvalid);
            }
        } finally {
            appendRows(samplesFile, SAMPLE_HEADER, pending);
            pending.clear();
            if (c.close != null) {
                try {
                    c.close.close();
                } catch (Exception ignored) {
                    // 关闭失败不影响已经写出的原始数据
                }
            }
        }
        System.out.printf("[tool-comparison] run=%s scenario=%s params=%s blocks=%s rows=%d invalid=%d%n",
                runId, c.scenario, c.params, blockOrders, totalRows, invalidRows);
        if (invalidRows > 0) {
            throw new AssertionError("场景 " + c.scenario + " 参数 " + c.params + " 有 " + invalidRows
                    + " 个无效批次；原始数据已保留在 " + samplesFile + "，请保留数据并用新的 run-id 完整重跑");
        }
    }

    private static void checkBaseResults(List<ToolInvocation> batch, List<ToolExecutionResult> results,
                                         BatchCheck check) {
        if (results == null) {
            check.fail("results 为 null");
            return;
        }
        if (results.size() != batch.size()) {
            check.fail("结果数量 " + results.size() + " != 调用数量 " + batch.size());
        }
        int n = Math.min(results.size(), batch.size());
        for (int i = 0; i < n; i++) {
            ToolExecutionResult result = results.get(i);
            ToolInvocation invocation = batch.get(i);
            if (result == null) {
                check.fail("结果[" + i + "] 为 null");
                continue;
            }
            if (!invocation.id().equals(result.id())) {
                check.fail("结果位置 " + i + " 的 ID 为 " + result.id() + "，期望 " + invocation.id());
            }
            if (!invocation.name().equals(result.name())) {
                check.fail("结果位置 " + i + " 的工具名为 " + result.name() + "，期望 " + invocation.name());
            }
            if (result.timedOut()) {
                check.timedOut++;
            }
            if (!result.successful()) {
                check.fail("调用 " + invocation.id() + " 失败: " + abbreviate(result.result(), 200));
            }
        }
    }

    // ------------------------------------------------------------------ 探针运行

    private void probeWrites(Path probesFile, String runId, String scenario, String params, Path dir,
                             Fixture fixture, int schedulerPoolCapacity, boolean withCommandObserver,
                             String extraNotes) throws Exception {
        List<String> failures = new ArrayList<>();
        for (boolean serialMode : new boolean[]{true, false}) {
            String mode = serialMode ? MODE_SERIAL : MODE_SCHEDULER;
            fixture.reset.run();
            ToolRegistry registry = newNativeRegistry(dir);
            List<String> events = Collections.synchronizedList(new ArrayList<>());
            try (WriteProbe probe = new WriteProbe(events)) {
                if (withCommandObserver) {
                    registry.setCommandExecutionObserver(event -> events.add("cmd:" + event.phase()));
                }
                List<ToolExecutionResult> results = serialMode
                        ? registry.executeSerially(fixture.batch)
                        : registry.executeTools(fixture.batch);
                BatchCheck check = new BatchCheck();
                checkBaseResults(fixture.batch, results, check);
                fixture.verifier.verify(results, check, serialMode);
                int perFileMax = probe.perFileMax();
                int peak = probe.peak.get();
                if (perFileMax > 1) {
                    check.fail("同一文件写入临界区峰值 " + perFileMax + " > 1");
                }
                if (peak > ToolRegistry.MAX_PARALLEL_TOOLS) {
                    check.fail("写入临界区峰值 " + peak + " 超过上限 " + ToolRegistry.MAX_PARALLEL_TOOLS);
                }
                if (serialMode && peak != 1) {
                    check.fail("串行组写入临界区峰值应为 1，实际 " + peak);
                }
                boolean cmdAfterWrites = true;
                if (withCommandObserver) {
                    int cmdStarted = indexOfPrefix(events, "cmd:STARTED");
                    int cmdFinished = indexOfPrefix(events, "cmd:FINISHED");
                    if (cmdStarted < 0 || cmdFinished < 0) {
                        check.fail("未观察到命令 STARTED/FINISHED 事件");
                        cmdAfterWrites = false;
                    } else {
                        for (int i = cmdStarted; i < events.size(); i++) {
                            String event = events.get(i);
                            if (event.startsWith("enter:") || event.startsWith("exit:")) {
                                check.fail("命令开始后仍有写入事件: " + event);
                                cmdAfterWrites = false;
                                break;
                            }
                        }
                        if (cmdFinished < cmdStarted) {
                            check.fail("命令 FINISHED 早于 STARTED");
                            cmdAfterWrites = false;
                        }
                    }
                }
                ProbeRow row = new ProbeRow();
                row.scenario = scenario;
                row.params = params;
                row.mode = mode;
                row.scope = withCommandObserver ? "write_critical_section+command_observer" : "write_critical_section";
                row.calls = fixture.batch.size();
                row.maxConcurrency = peak;
                row.perFileMaxWrites = perFileMax;
                row.poolCapacity = serialMode ? 0 : schedulerPoolCapacity;
                row.orderEvents = String.join("|", events);
                row.valid = check.errors == 0;
                row.notes = joinNotes(extraNotes,
                        withCommandObserver ? "cmd_started_after_all_writes=" + cmdAfterWrites : "");
                appendProbeRow(probesFile, runId, row);
                if (!row.valid) {
                    failures.add(scenario + "/" + mode + ": " + check.problems);
                }
            }
        }
        if (!failures.isEmpty()) {
            throw new AssertionError("探针验证失败 " + scenario + ": " + failures);
        }
    }

    private void probeM1Ordering(Path probesFile, String runId, Path dir) throws Exception {
        Fixture fixture = m1Fixture(dir);
        List<String> failures = new ArrayList<>();
        for (boolean serialMode : new boolean[]{true, false}) {
            String mode = serialMode ? MODE_SERIAL : MODE_SCHEDULER;
            fixture.reset.run();
            OrderingRegistry registry = new OrderingRegistry();
            registry.setProjectPath(dir.toString());
            List<ToolExecutionResult> results = serialMode
                    ? registry.executeSerially(fixture.batch)
                    : registry.executeTools(fixture.batch);
            BatchCheck check = new BatchCheck();
            checkBaseResults(fixture.batch, results, check);
            fixture.verifier.verify(results, check, serialMode);
            List<String> events = new ArrayList<>(registry.events);
            int cmdExit = indexOfPrefix(events, "exit:execute_command(");
            int r3Enter = events.indexOf("enter:read_file({\"path\":\"r3.txt\"})");
            boolean r3AfterCmd = cmdExit >= 0 && r3Enter > cmdExit;
            if (!r3AfterCmd) {
                check.fail("后续读取未等待命令结束: cmdExit=" + cmdExit + " r3Enter=" + r3Enter);
            }
            int firstEditEnter = indexOfPrefix(events, "enter:edit_file(");
            int r1Exit = events.indexOf("exit:read_file({\"path\":\"r1.txt\"})");
            int r2Exit = events.indexOf("exit:read_file({\"path\":\"r2.txt\"})");
            if (firstEditEnter < 0 || r1Exit < 0 || r2Exit < 0 || firstEditEnter < Math.max(r1Exit, r2Exit)) {
                check.fail("初始两次读取未在写入开始前结束: firstEditEnter=" + firstEditEnter
                        + " r1Exit=" + r1Exit + " r2Exit=" + r2Exit);
            }
            ProbeRow row = new ProbeRow();
            row.scenario = "M1";
            row.params = "reads=3;writes=3;commands=1";
            row.mode = mode;
            row.scope = "tool_entry_wrapper(order_only)";
            row.calls = fixture.batch.size();
            row.maxConcurrency = registry.peak.get();
            row.perFileMaxWrites = null;
            row.poolCapacity = serialMode ? 0 : 2;
            row.orderEvents = String.join("|", events);
            row.valid = check.errors == 0;
            row.notes = "测试子类覆盖 executeToolOutput；写段因 isDefinitelyApprovalFree=false 退回串行，"
                    + "只用于核对读取/命令/后续读取的开始结束顺序;r3_starts_after_cmd_exit=" + r3AfterCmd;
            appendProbeRow(probesFile, runId, row);
            if (!row.valid) {
                failures.add("M1/" + mode + "(wrapper): " + check.problems);
            }
        }
        if (!failures.isEmpty()) {
            throw new AssertionError("M1 顺序探针失败: " + failures);
        }
    }

    private void probeR1(Path probesFile, String runId) throws Exception {
        int[] counts = {4, 8, 20};
        int[] sizes = {4 * 1024, 256 * 1024};
        List<String> failures = new ArrayList<>();
        for (int count : counts) {
            for (int size : sizes) {
                String sizeLabel = size == 4096 ? "4KiB" : "256KiB";
                Path dir = tempDir.resolve("probe-r1-" + count + "-" + sizeLabel);
                R1Fixture fixture = createR1Fixture(dir, count, size);
                for (boolean serialMode : new boolean[]{true, false}) {
                    String mode = serialMode ? MODE_SERIAL : MODE_SCHEDULER;
                    OrderingRegistry registry = new OrderingRegistry();
                    registry.setProjectPath(dir.toString());
                    List<ToolExecutionResult> results = serialMode
                            ? registry.executeSerially(fixture.batch())
                            : registry.executeTools(fixture.batch());
                    BatchCheck check = new BatchCheck();
                    checkBaseResults(fixture.batch(), results, check);
                    r1Verifier(fixture).verify(results, check, serialMode);
                    int minLen = Integer.MAX_VALUE;
                    int maxLen = 0;
                    int truncated = 0;
                    for (ToolExecutionResult result : results) {
                        String text = result == null || result.result() == null ? "" : result.result();
                        minLen = Math.min(minLen, text.length());
                        maxLen = Math.max(maxLen, text.length());
                        if (text.contains("已截断")) truncated++;
                    }
                    if (minLen == Integer.MAX_VALUE) minLen = 0;
                    ProbeRow row = new ProbeRow();
                    row.scenario = "R1";
                    row.params = "files=" + count + ";size=" + sizeLabel;
                    row.mode = mode;
                    row.scope = "tool_entry_wrapper(read_only)";
                    row.calls = count;
                    row.maxConcurrency = registry.peak.get();
                    row.perFileMaxWrites = null;
                    row.poolCapacity = serialMode ? 0 : Math.min(count, ToolRegistry.MAX_PARALLEL_TOOLS);
                    row.returnedCharsMin = minLen;
                    row.returnedCharsMax = maxLen;
                    row.truncatedCount = truncated;
                    row.orderEvents = String.join("|", registry.events);
                    row.valid = check.errors == 0;
                    row.notes = "configured_bytes=" + size + ";unranged_read_returns_full=true;"
                            + "wrapper只记录工具入口顺序，只读并行路径不受子类影响";
                    appendProbeRow(probesFile, runId, row);
                    if (!row.valid) {
                        failures.add("R1/" + count + "/" + sizeLabel + "/" + mode + ": " + check.problems);
                    }
                }
            }
        }
        if (!failures.isEmpty()) {
            throw new AssertionError("R1 探针失败: " + failures);
        }
    }

    private void probeR2(Path probesFile, String runId) throws Exception {
        Path dir = tempDir.resolve("probe-r2");
        List<ToolInvocation> batch = createR2Fixture(dir);
        List<String> failures = new ArrayList<>();
        for (boolean serialMode : new boolean[]{true, false}) {
            String mode = serialMode ? MODE_SERIAL : MODE_SCHEDULER;
            OrderingRegistry registry = new OrderingRegistry();
            registry.setProjectPath(dir.toString());
            List<ToolExecutionResult> results = serialMode
                    ? registry.executeSerially(batch)
                    : registry.executeTools(batch);
            BatchCheck check = new BatchCheck();
            checkBaseResults(batch, results, check);
            verifyR2(results, check);
            ProbeRow row = new ProbeRow();
            row.scenario = "R2";
            row.params = "read=1;list=1;glob=1;grep=1";
            row.mode = mode;
            row.scope = "tool_entry_wrapper(read_only)";
            row.calls = batch.size();
            row.maxConcurrency = registry.peak.get();
            row.perFileMaxWrites = null;
            row.poolCapacity = serialMode ? 0 : Math.min(batch.size(), ToolRegistry.MAX_PARALLEL_TOOLS);
            row.orderEvents = String.join("|", registry.events);
            row.valid = check.errors == 0;
            row.notes = "wrapper只记录工具入口顺序，只读并行路径不受子类影响";
            appendProbeRow(probesFile, runId, row);
            if (!row.valid) {
                failures.add("R2/" + mode + ": " + check.problems);
            }
        }
        if (!failures.isEmpty()) {
            throw new AssertionError("R2 探针失败: " + failures);
        }
    }

    private void probeN1(Path probesFile, String runId) throws Exception {
        Path dir = tempDir.resolve("probe-n1");
        Files.createDirectories(dir);
        List<String> failures = new ArrayList<>();
        try (LocalHttpFixture server = new LocalHttpFixture()) {
            ToolRegistry registry = newFetchRegistry(dir, server);
            for (String combo : n1Combos()) {
                int requests = comboRequests(combo);
                int delay = comboDelay(combo);
                List<ToolInvocation> batch = fetchBatch(server, requests, delay);
                for (boolean serialMode : new boolean[]{true, false}) {
                    String mode = serialMode ? MODE_SERIAL : MODE_SCHEDULER;
                    server.resetForBatch();
                    List<ToolExecutionResult> results = serialMode
                            ? registry.executeSerially(batch)
                            : registry.executeTools(batch);
                    BatchCheck check = new BatchCheck();
                    checkBaseResults(batch, results, check);
                    verifyN1(results, requests, delay, server, serialMode, check);
                    ProbeRow row = new ProbeRow();
                    row.scenario = "N1";
                    row.params = "requests=" + requests + ";delay_ms=" + delay;
                    row.mode = mode;
                    row.scope = "server_side_handler";
                    row.calls = requests;
                    row.maxConcurrency = server.peak();
                    row.perFileMaxWrites = null;
                    row.poolCapacity = serialMode ? 0 : Math.min(requests, ToolRegistry.MAX_PARALLEL_TOOLS);
                    row.serverRequests = server.requests();
                    row.serverPeak = server.peak();
                    row.orderEvents = String.join("|", server.events());
                    row.valid = check.errors == 0;
                    row.notes = "本地回环 HTTP 服务 + 测试 NetworkPolicy 替身；只验证调度器，不代表真实公网性能";
                    appendProbeRow(probesFile, runId, row);
                    if (!row.valid) {
                        failures.add("N1/" + requests + "x" + delay + "/" + mode + ": " + check.problems);
                    }
                }
            }
        }
        if (!failures.isEmpty()) {
            throw new AssertionError("N1 探针失败: " + failures);
        }
    }

    // ------------------------------------------------------------------ 场景夹具

    private static Fixture w1Fixture(Path dir) throws IOException {
        Files.createDirectories(dir);
        List<ToolInvocation> batch = new ArrayList<>();
        List<String> contents = new ArrayList<>();
        for (int i = 1; i <= 20; i++) {
            String content = "SimpleCLI W1 comparison sample line.\n".repeat(20) + "file=" + i + "\n";
            contents.add(content);
            batch.add(WriteBatchConcurrencyTest.invocation("w" + i, "write_file", "file" + i + ".txt", content));
        }
        ThrowingRunnable reset = () -> {
            for (int i = 1; i <= 20; i++) {
                Files.writeString(dir.resolve("file" + i + ".txt"),
                        "stale-content-before-batch file=" + i + "\n", StandardCharsets.UTF_8);
            }
        };
        BatchVerifier verifier = (results, check, serialMode) -> {
            for (int i = 0; i < 20 && i < results.size(); i++) {
                ToolExecutionResult result = results.get(i);
                if (result == null) {
                    continue;
                }
                String actual = Files.readString(dir.resolve("file" + (i + 1) + ".txt"), StandardCharsets.UTF_8);
                if (!contents.get(i).equals(actual)) {
                    check.fail("file" + (i + 1) + ".txt 内容不符: " + abbreviate(actual, 120));
                }
                String expectedResult = "文件已写入: file" + (i + 1) + ".txt";
                if (!expectedResult.equals(result.result())) {
                    check.fail("write_file 返回内容不符: " + abbreviate(result.result(), 120));
                }
            }
        };
        return new Fixture(batch, reset, verifier);
    }

    private static Fixture w2Fixture(Path dir) throws IOException {
        Files.createDirectories(dir);
        List<ToolInvocation> batch = new ArrayList<>();
        for (int i = 1; i <= 20; i++) {
            batch.add(edit("e" + i, "chain.txt", "counter=" + (i - 1), "counter=" + i));
        }
        ThrowingRunnable reset = () -> Files.writeString(dir.resolve("chain.txt"), "counter=0\n",
                StandardCharsets.UTF_8);
        BatchVerifier verifier = (results, check, serialMode) -> {
            String finalContent = Files.readString(dir.resolve("chain.txt"), StandardCharsets.UTF_8);
            if (!"counter=20\n".equals(finalContent)) {
                check.fail("chain.txt 最终内容应为 counter=20，实际 " + abbreviate(finalContent, 120));
            }
            for (int i = 0; i < results.size(); i++) {
                ToolExecutionResult result = results.get(i);
                if (result != null && !"文件已编辑: chain.txt".equals(result.result())) {
                    check.fail("edit_file 返回内容不符: " + abbreviate(result.result(), 120));
                }
            }
        };
        return new Fixture(batch, reset, verifier);
    }

    private static Fixture w3Fixture(Path dir) throws IOException {
        Files.createDirectories(dir);
        List<ToolInvocation> batch = new ArrayList<>();
        for (int round = 1; round <= 4; round++) {
            for (int file = 1; file <= 5; file++) {
                batch.add(edit("e" + round + "-" + file, "f" + file + ".txt",
                        "step=" + (round - 1), "step=" + round));
            }
        }
        ThrowingRunnable reset = () -> {
            for (int file = 1; file <= 5; file++) {
                Files.writeString(dir.resolve("f" + file + ".txt"), "step=0\n", StandardCharsets.UTF_8);
            }
        };
        BatchVerifier verifier = (results, check, serialMode) -> {
            for (int file = 1; file <= 5; file++) {
                String actual = Files.readString(dir.resolve("f" + file + ".txt"), StandardCharsets.UTF_8);
                if (!"step=4\n".equals(actual)) {
                    check.fail("f" + file + ".txt 最终内容应为 step=4，实际 " + abbreviate(actual, 120));
                }
            }
            for (int i = 0; i < results.size(); i++) {
                ToolExecutionResult result = results.get(i);
                int file = (i % 5) + 1;
                String expectedResult = "文件已编辑: f" + file + ".txt";
                if (result != null && !expectedResult.equals(result.result())) {
                    check.fail("edit_file 返回内容不符: " + abbreviate(result.result(), 120));
                }
            }
        };
        return new Fixture(batch, reset, verifier);
    }

    private static Fixture m1Fixture(Path dir) throws IOException {
        Files.createDirectories(dir);
        List<ToolInvocation> batch = List.of(
                read("r1", "r1.txt"),
                read("r2", "r2.txt"),
                edit("a1", "w1.txt", "step=0", "step=1"),
                edit("b1", "w2.txt", "step=0", "step=1"),
                edit("a2", "w1.txt", "step=1", "step=2"),
                new ToolInvocation("cmd", "execute_command", "{\"command\":\"echo simplecli-benchmark\"}"),
                read("r3", "r3.txt"));
        ThrowingRunnable reset = () -> {
            Files.writeString(dir.resolve("r1.txt"), "read target one\n", StandardCharsets.UTF_8);
            Files.writeString(dir.resolve("r2.txt"), "read target two\n", StandardCharsets.UTF_8);
            Files.writeString(dir.resolve("r3.txt"), "read target three\n", StandardCharsets.UTF_8);
            Files.writeString(dir.resolve("w1.txt"), "step=0\n", StandardCharsets.UTF_8);
            Files.writeString(dir.resolve("w2.txt"), "step=0\n", StandardCharsets.UTF_8);
        };
        BatchVerifier verifier = (results, check, serialMode) -> {
            if (results.size() >= 7) {
                expectResult(check, results.get(0), "文件内容:\nread target one\n", "r1");
                expectResult(check, results.get(1), "文件内容:\nread target two\n", "r2");
                expectResult(check, results.get(2), "文件已编辑: w1.txt", "a1");
                expectResult(check, results.get(3), "文件已编辑: w2.txt", "b1");
                expectResult(check, results.get(4), "文件已编辑: w1.txt", "a2");
                ToolExecutionResult cmd = results.get(5);
                if (cmd == null || cmd.result() == null || !cmd.result().contains("simplecli-benchmark")) {
                    check.fail("execute_command 输出缺少 simplecli-benchmark: "
                            + abbreviate(cmd == null ? null : cmd.result(), 160));
                }
                expectResult(check, results.get(6), "文件内容:\nread target three\n", "r3");
            }
            String w1 = Files.readString(dir.resolve("w1.txt"), StandardCharsets.UTF_8);
            String w2 = Files.readString(dir.resolve("w2.txt"), StandardCharsets.UTF_8);
            if (!"step=2\n".equals(w1)) {
                check.fail("w1.txt 最终内容应为 step=2，实际 " + abbreviate(w1, 80));
            }
            if (!"step=1\n".equals(w2)) {
                check.fail("w2.txt 最终内容应为 step=1，实际 " + abbreviate(w2, 80));
            }
        };
        return new Fixture(batch, reset, verifier);
    }

    private static void expectResult(BatchCheck check, ToolExecutionResult result, String expected, String label) {
        if (result == null) {
            check.fail(label + " 结果为 null");
            return;
        }
        if (!expected.equals(result.result())) {
            check.fail(label + " 返回内容不符: " + abbreviate(result.result(), 160));
        }
    }

    private record R1Fixture(List<ToolInvocation> batch, List<String> expected) {
    }

    private static R1Fixture createR1Fixture(Path dir, int count, int size) throws IOException {
        Files.createDirectories(dir);
        List<ToolInvocation> batch = new ArrayList<>();
        List<String> expected = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            String name = String.format(Locale.ROOT, "f%02d.txt", i);
            String content = r1Content(i, size);
            Files.writeString(dir.resolve(name), content, StandardCharsets.UTF_8);
            expected.add("文件内容:\n" + content);
            batch.add(read("r" + i, name));
        }
        return new R1Fixture(List.copyOf(batch), List.copyOf(expected));
    }

    private static BatchVerifier r1Verifier(R1Fixture fixture) {
        return (results, check, serialMode) -> {
            int n = Math.min(fixture.expected().size(), results.size());
            for (int i = 0; i < n; i++) {
                ToolExecutionResult result = results.get(i);
                String actual = result == null ? null : result.result();
                String expected = fixture.expected().get(i);
                if (!expected.equals(actual)) {
                    check.fail("read_file 返回内容不符 r" + (i + 1) + ": expectedLen=" + expected.length()
                            + " actualLen=" + (actual == null ? -1 : actual.length()));
                }
            }
        };
    }

    private static String r1Content(int index, int size) {
        String header = "R1-FILE-" + index + " ";
        String unit = "abcdefghijklmnopqrstuvwxyz0123456789\n";
        StringBuilder sb = new StringBuilder(size);
        sb.append(header);
        while (sb.length() + unit.length() <= size) {
            sb.append(unit);
        }
        while (sb.length() < size) {
            sb.append('x');
        }
        String tail = "END-" + index;
        sb.replace(size - tail.length(), size, tail);
        return sb.toString();
    }

    private static List<ToolInvocation> createR2Fixture(Path dir) throws IOException {
        Files.createDirectories(dir.resolve("src").resolve("nested"));
        Files.createDirectories(dir.resolve("docs"));
        Files.writeString(dir.resolve("src").resolve("alpha.java"), R2_ALPHA, StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("src").resolve("beta.java"),
                "package demo;\n\npublic class Beta {\n}\n", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("src").resolve("nested").resolve("gamma.java"), R2_GAMMA, StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("docs").resolve("readme.md"),
                "# R2 fixture\n\nNo code search needle in docs.\n", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("docs").resolve("notes.txt"), "notes line\n", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("root.txt"), "root file\n", StandardCharsets.UTF_8);
        return List.of(
                read("read", "src/alpha.java"),
                new ToolInvocation("list", "list_dir", "{\"path\":\".\"}"),
                new ToolInvocation("glob", "glob_files", "{\"pattern\":\"**/*.java\"}"),
                new ToolInvocation("grep", "grep_code", "{\"pattern\":\"NEEDLE_ALPHA\",\"path\":\".\"}"));
    }

    private static void verifyR2(List<ToolExecutionResult> results, BatchCheck check) {
        if (results.size() < 4) {
            return;
        }
        String readText = results.get(0) == null ? null : results.get(0).result();
        if (!("文件内容:\n" + R2_ALPHA).equals(readText)) {
            check.fail("read_file 结果不符: " + abbreviate(readText, 160));
        }
        String listText = results.get(1) == null ? "" : results.get(1).result();
        for (String entry : List.of("[D] src", "[D] docs", "[F] root.txt")) {
            if (!listText.contains(entry)) {
                check.fail("list_dir 缺少 " + entry + ": " + abbreviate(listText, 200));
            }
        }
        String globText = results.get(2) == null ? "" : results.get(2).result();
        if (!globText.contains("匹配文件 3 个")) {
            check.fail("glob_files 数量不符: " + abbreviate(globText, 200));
        }
        for (String file : List.of("src/alpha.java", "src/beta.java", "src/nested/gamma.java")) {
            if (!globText.contains(file)) {
                check.fail("glob_files 缺少 " + file + ": " + abbreviate(globText, 240));
            }
        }
        String grepText = results.get(3) == null ? "" : results.get(3).result();
        if (!grepText.contains("匹配结果 2 条")) {
            check.fail("grep_code 命中数量不符: " + abbreviate(grepText, 240));
        }
        for (String hit : List.of("src/alpha.java:4", "src/nested/gamma.java:5")) {
            if (!grepText.contains(hit)) {
                check.fail("grep_code 缺少命中 " + hit + ": " + abbreviate(grepText, 280));
            }
        }
    }

    private static List<ToolInvocation> fetchBatch(LocalHttpFixture server, int requests, int delay) {
        List<ToolInvocation> batch = new ArrayList<>();
        for (int i = 1; i <= requests; i++) {
            String url = "http://127.0.0.1:" + server.port() + "/item/" + i + "?delay=" + delay;
            batch.add(new ToolInvocation("f" + i, "web_fetch",
                    "{\"url\":\"" + url + "\",\"max_chars\":2000}"));
        }
        return List.copyOf(batch);
    }

    private static void verifyN1(List<ToolExecutionResult> results, int requests, int delay,
                                 LocalHttpFixture server, boolean serialMode, BatchCheck check) {
        server.awaitIdle();
        for (int i = 0; i < requests && i < results.size(); i++) {
            ToolExecutionResult result = results.get(i);
            if (result == null) {
                continue;
            }
            String text = result.result() == null ? "" : result.result();
            String url = "http://127.0.0.1:" + server.port() + "/item/" + (i + 1) + "?delay=" + delay;
            if (!text.startsWith("🌐 抓取: " + url)) {
                check.fail("f" + (i + 1) + " 返回 URL 不符: " + abbreviate(text, 160));
            }
            if (!text.contains("PAYLOAD-" + (i + 1) + "-DELAY-" + delay)) {
                check.fail("f" + (i + 1) + " 响应正文不符: " + abbreviate(text, 200));
            }
            if (!text.contains("N1 item " + (i + 1))) {
                check.fail("f" + (i + 1) + " 标题不符: " + abbreviate(text, 200));
            }
        }
        if (server.requests() != requests) {
            check.fail("服务端收到请求 " + server.requests() + " 次，期望 " + requests + "（防止缓存命中/跳过）");
        }
        if (!server.allPathsFetchedOnce(requests)) {
            check.fail("每个 URL 必须恰好请求一次: " + server.perPathSummary());
        }
        int peak = server.peak();
        if (peak < 1) {
            check.fail("服务端未观察到任何请求处理");
        }
        if (serialMode && peak != 1) {
            check.fail("串行组服务端处理峰值应为 1，实际 " + peak);
        }
        if (!serialMode && peak > ToolRegistry.MAX_PARALLEL_TOOLS) {
            check.fail("调度器服务端处理峰值超过上限 " + ToolRegistry.MAX_PARALLEL_TOOLS + ": " + peak);
        }
    }

    // ------------------------------------------------------------------ 工具方法

    private static ToolRegistry newNativeRegistry(Path projectDir) throws IOException {
        Files.createDirectories(projectDir);
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(projectDir.toString());
        if (registry.getClass() != ToolRegistry.class) {
            throw new IllegalStateException("对照测试必须使用原生 ToolRegistry（isDefinitelyApprovalFree 检查 getClass）");
        }
        return registry;
    }

    private static ToolRegistry newFetchRegistry(Path projectDir, LocalHttpFixture server) throws IOException {
        Files.createDirectories(projectDir);
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(projectDir.toString());
        registry.installWebDependencies(new OfflineSearchProvider(), new WebFetcher(),
                new LoopbackOnlyTestPolicy(server.port()));
        if (registry.getClass() != ToolRegistry.class) {
            throw new IllegalStateException("web_fetch 对照必须使用原生 ToolRegistry");
        }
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

    private static String abbreviate(String text, int max) {
        if (text == null) {
            return "<null>";
        }
        String singleLine = text.replace("\r", "\\r").replace("\n", "\\n");
        return singleLine.length() <= max ? singleLine : singleLine.substring(0, max) + "...";
    }

    private static int indexOfPrefix(List<String> events, String prefix) {
        for (int i = 0; i < events.size(); i++) {
            if (events.get(i).startsWith(prefix)) {
                return i;
            }
        }
        return -1;
    }

    private static String joinNotes(String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            if (part == null || part.isBlank()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(';');
            }
            sb.append(part);
        }
        return sb.toString();
    }

    private static List<String> n1Combos() {
        String raw = System.getProperty("simplecli.tool.comparison.n1", "4x50,4x200,8x50,8x200");
        List<String> combos = new ArrayList<>();
        for (String part : raw.split(",")) {
            String trimmed = part.trim().toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty()) {
                combos.add(trimmed);
            }
        }
        return combos;
    }

    private static int comboRequests(String combo) {
        String[] parts = combo.split("x");
        if (parts.length != 2) {
            throw new IllegalArgumentException("N1 组合格式应为 <请求数>x<延迟毫秒>: " + combo);
        }
        return Integer.parseInt(parts[0].trim());
    }

    private static int comboDelay(String combo) {
        String[] parts = combo.split("x");
        return Integer.parseInt(parts[1].trim());
    }

    // ------------------------------------------------------------------ 属性与 CSV

    private static boolean comparisonEnabled() {
        return Boolean.getBoolean("simplecli.tool.comparison");
    }

    private static boolean probeMode() {
        return Boolean.getBoolean("simplecli.tool.comparison.probe");
    }

    private static String runId() {
        return System.getProperty("simplecli.tool.comparison.run-id", "main");
    }

    private static String blockOrders() {
        String value = System.getProperty("simplecli.tool.comparison.blocks", "ABBA")
                .trim().toUpperCase(Locale.ROOT);
        long aCount = value.chars().filter(ch -> ch == 'A').count();
        long bCount = value.chars().filter(ch -> ch == 'B').count();
        if (value.length() != 4 || aCount != 2 || bCount != 2) {
            throw new IllegalArgumentException("区块顺序必须是 4 个字母、2 个 A 和 2 个 B，实际: " + value);
        }
        return value;
    }

    private static int warmupRounds() {
        return Integer.parseInt(System.getProperty("simplecli.tool.comparison.warmup", "5"));
    }

    private static int measuredRounds() {
        return Integer.parseInt(System.getProperty("simplecli.tool.comparison.rounds", "30"));
    }

    private static Set<String> selectedScenarios() {
        String raw = System.getProperty("simplecli.tool.comparison.scenarios", "W1,W2,W3,M1,R1,R2,N1");
        java.util.LinkedHashSet<String> selected = new java.util.LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String trimmed = part.trim().toUpperCase(Locale.ROOT);
            if (!trimmed.isEmpty()) {
                selected.add(trimmed);
            }
        }
        return selected;
    }

    private static void requireScenario(String scenario) {
        assumeTrue(comparisonEnabled() && !probeMode() && selectedScenarios().contains(scenario),
                "对照基准默认跳过：需要 -Dsimplecli.tool.comparison=true 且 scenarios 包含 " + scenario);
    }

    private static Path outputDir() {
        String configured = System.getProperty("simplecli.tool.comparison.out");
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured).toAbsolutePath();
        }
        Path dir = Path.of("").toAbsolutePath();
        while (dir != null && !Files.isDirectory(dir.resolve("simple-coding-agent"))) {
            dir = dir.getParent();
        }
        Path root = dir == null ? Path.of("").toAbsolutePath() : dir;
        return root.resolve("output").resolve("tool-parallel-comparison").resolve("samples");
    }

    private static Path samplesFile() {
        return outputDir().resolve(runId() + "-samples.csv");
    }

    private static String sampleRow(String runId, String scenario, String params, String mode, int block,
                                    int round, boolean warmup, long elapsedNs, int calls, int errors,
                                    boolean valid, char blockOrder, int timedOut) {
        return csv(runId, scenario, params, mode, Integer.toString(block), Integer.toString(round),
                Boolean.toString(warmup), Long.toString(elapsedNs), Integer.toString(calls),
                Integer.toString(errors), Boolean.toString(valid), Character.toString(blockOrder),
                Integer.toString(timedOut));
    }

    private static String csv(String... fields) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < fields.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(csvField(fields[i]));
        }
        return sb.toString();
    }

    private static String csvField(String value) {
        if (value == null) {
            return "";
        }
        if (value.indexOf(',') < 0 && value.indexOf('"') < 0 && value.indexOf('\n') < 0 && value.indexOf('\r') < 0) {
            return value;
        }
        return '"' + value.replace("\"", "\"\"") + '"';
    }

    private static void appendRows(Path file, String header, List<String> rows) throws IOException {
        if (rows.isEmpty()) {
            return;
        }
        Files.createDirectories(file.getParent());
        boolean fresh = !Files.exists(file) || Files.size(file) == 0L;
        List<String> lines = new ArrayList<>();
        if (fresh) {
            lines.add(header);
        }
        lines.addAll(rows);
        Files.write(file, lines, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private static void appendProbeRow(Path file, String runId, ProbeRow row) throws IOException {
        appendRows(file, PROBE_HEADER, List.of(row.toCsv(runId)));
    }

    // ------------------------------------------------------------------ 类型

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    @FunctionalInterface
    private interface BatchVerifier {
        void verify(List<ToolExecutionResult> results, BatchCheck check, boolean serialMode) throws Exception;
    }

    private static final class BatchCheck {
        int errors;
        int timedOut;
        final List<String> problems = new ArrayList<>();

        void fail(String message) {
            errors++;
            if (problems.size() < 10) {
                problems.add(abbreviate(message, 300));
            }
        }
    }

    private static final class Fixture {
        final List<ToolInvocation> batch;
        final ThrowingRunnable reset;
        final BatchVerifier verifier;

        Fixture(List<ToolInvocation> batch, ThrowingRunnable reset, BatchVerifier verifier) {
            this.batch = List.copyOf(batch);
            this.reset = reset;
            this.verifier = verifier;
        }
    }

    private static final class ScenarioCase {
        final String scenario;
        final String params;
        final ToolRegistry registry;
        final List<ToolInvocation> batch;
        final ThrowingRunnable reset;
        final BatchVerifier verifier;
        final AutoCloseable close;

        ScenarioCase(String scenario, String params, ToolRegistry registry, List<ToolInvocation> batch,
                     ThrowingRunnable reset, BatchVerifier verifier, AutoCloseable close) {
            this.scenario = scenario;
            this.params = params;
            this.registry = registry;
            this.batch = List.copyOf(batch);
            this.reset = reset;
            this.verifier = verifier;
            this.close = close;
        }
    }

    private static final class ProbeRow {
        String scenario = "";
        String params = "";
        String mode = "";
        String scope = "";
        int calls;
        Integer maxConcurrency;
        Integer perFileMaxWrites;
        Integer poolCapacity;
        Integer serverRequests;
        Integer serverPeak;
        Integer returnedCharsMin;
        Integer returnedCharsMax;
        Integer truncatedCount;
        String orderEvents = "";
        boolean valid;
        String notes = "";

        String toCsv(String runId) {
            return csv(runId, scenario, params, mode, scope, Integer.toString(calls),
                    str(maxConcurrency), str(perFileMaxWrites), str(poolCapacity), str(serverRequests),
                    str(serverPeak), str(returnedCharsMin), str(returnedCharsMax), str(truncatedCount),
                    orderEvents, Boolean.toString(valid), notes);
        }

        private static String str(Integer value) {
            return value == null ? "" : Integer.toString(value);
        }
    }

    /** 写入临界区探针：只在 WriteCoordinator 真正加锁后的临界区内触发，记录并发峰值与进入/退出顺序。 */
    private static final class WriteProbe implements AutoCloseable {
        final AtomicInteger inside = new AtomicInteger();
        final AtomicInteger peak = new AtomicInteger();
        final ConcurrentHashMap<String, AtomicInteger> perFile = new ConcurrentHashMap<>();
        final ConcurrentHashMap<String, AtomicInteger> perFilePeak = new ConcurrentHashMap<>();
        final List<String> events;

        WriteProbe(List<String> events) {
            this.events = events;
            WriteCoordinator.fileCriticalEntryProbe = target -> {
                String name = target.getFileName().toString();
                int current = inside.incrementAndGet();
                peak.accumulateAndGet(current, Math::max);
                int fileCurrent = perFile.computeIfAbsent(name, key -> new AtomicInteger()).incrementAndGet();
                perFilePeak.computeIfAbsent(name, key -> new AtomicInteger()).accumulateAndGet(fileCurrent, Math::max);
                events.add("enter:" + name);
            };
            WriteCoordinator.fileCriticalExitProbe = target -> {
                String name = target.getFileName().toString();
                events.add("exit:" + name);
                perFile.computeIfAbsent(name, key -> new AtomicInteger()).decrementAndGet();
                inside.decrementAndGet();
            };
        }

        int perFileMax() {
            int max = 0;
            for (AtomicInteger value : perFilePeak.values()) {
                max = Math.max(max, value.get());
            }
            return max;
        }

        @Override
        public void close() {
            WriteCoordinator.fileCriticalEntryProbe = null;
            WriteCoordinator.fileCriticalExitProbe = null;
        }
    }

    /** 只读场景与调用顺序探针：记录工具入口的同时/先后。子类只用于探针，计时组用原生实例。 */
    private static final class OrderingRegistry extends ToolRegistry {
        final AtomicInteger active = new AtomicInteger();
        final AtomicInteger peak = new AtomicInteger();
        final List<String> events = Collections.synchronizedList(new ArrayList<>());

        @Override
        public ToolOutput executeToolOutput(String name, String argumentsJson) {
            int current = active.incrementAndGet();
            peak.accumulateAndGet(current, Math::max);
            String label = name + "(" + argumentsJson + ")";
            events.add("enter:" + label);
            try {
                return super.executeToolOutput(name, argumentsJson);
            } finally {
                events.add("exit:" + label);
                active.decrementAndGet();
            }
        }
    }

    /**
     * 本地回环 HTTP 服务：多线程处理请求，按 query 参数 delay 延迟响应，记录请求数、处理峰值、
     * 每个路径命中次数和开始/结束顺序。仅在测试内使用，结束后关闭服务与线程池。
     */
    private static final class LocalHttpFixture implements AutoCloseable {
        private final HttpServer server;
        private final ExecutorService executor;
        private final AtomicInteger requests = new AtomicInteger();
        private final AtomicInteger active = new AtomicInteger();
        private final AtomicInteger peak = new AtomicInteger();
        private final ConcurrentHashMap<String, AtomicInteger> perPath = new ConcurrentHashMap<>();
        private final List<String> events = Collections.synchronizedList(new ArrayList<>());

        LocalHttpFixture() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            executor = Executors.newFixedThreadPool(16, runnable -> {
                Thread thread = new Thread(runnable, "n1-http-server");
                thread.setDaemon(true);
                return thread;
            });
            server.setExecutor(executor);
            server.createContext("/item/", this::handle);
            server.start();
        }

        int port() {
            return server.getAddress().getPort();
        }

        private void handle(HttpExchange exchange) throws IOException {
            String path = exchange.getRequestURI().getPath();
            int delay = queryInt(exchange.getRequestURI().getRawQuery(), "delay");
            int current = active.incrementAndGet();
            peak.accumulateAndGet(current, Math::max);
            requests.incrementAndGet();
            perPath.computeIfAbsent(path, key -> new AtomicInteger()).incrementAndGet();
            events.add("enter:" + path);
            boolean released = false;
            try {
                if (delay > 0) {
                    Thread.sleep(delay);
                }
                String index = path.startsWith("/item/") ? path.substring("/item/".length()) : "0";
                byte[] body = ("<html><head><title>N1 item " + index + "</title></head><body><article><p>PAYLOAD-"
                        + index + "-DELAY-" + delay + "</p></article></body></html>")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
                // 在把响应交还给客户端之前退出“处理中”计数，否则客户端（同一工具线程）立刻发起的
                // 下一个请求会与尚未执行 finally 的旧 handler 重叠，串行组也会被误记成并发 2。
                events.add("exit:" + path);
                active.decrementAndGet();
                released = true;
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                if (!released) {
                    events.add("exit:" + path);
                    active.decrementAndGet();
                }
                exchange.close();
            }
        }

        void resetForBatch() {
            awaitIdle();
            requests.set(0);
            peak.set(0);
            perPath.clear();
            events.clear();
        }

        void awaitIdle() {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (active.get() != 0 && System.nanoTime() < deadline) {
                try {
                    Thread.sleep(1);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        int requests() {
            return requests.get();
        }

        int peak() {
            return peak.get();
        }

        List<String> events() {
            return new ArrayList<>(events);
        }

        boolean allPathsFetchedOnce(int expected) {
            if (perPath.size() != expected) {
                return false;
            }
            for (AtomicInteger count : perPath.values()) {
                if (count.get() != 1) {
                    return false;
                }
            }
            return true;
        }

        String perPathSummary() {
            StringBuilder sb = new StringBuilder();
            perPath.forEach((path, count) -> {
                if (sb.length() > 0) {
                    sb.append(';');
                }
                sb.append(path).append('=').append(count.get());
            });
            return sb.toString();
        }

        private static int queryInt(String rawQuery, String key) {
            if (rawQuery == null) {
                return 0;
            }
            for (String part : rawQuery.split("&")) {
                int eq = part.indexOf('=');
                if (eq > 0 && part.substring(0, eq).equals(key)) {
                    try {
                        return Integer.parseInt(part.substring(eq + 1));
                    } catch (NumberFormatException ignored) {
                        return 0;
                    }
                }
            }
            return 0;
        }

        @Override
        public void close() {
            server.stop(0);
            executor.shutdownNow();
        }
    }

    /** 测试专用网络策略替身：只放行本测试的 127.0.0.1 服务，并跳过生产限流（30 次/60 秒）。 */
    private static final class LoopbackOnlyTestPolicy extends NetworkPolicy {
        private final String prefix;

        LoopbackOnlyTestPolicy(int port) {
            this.prefix = "http://127.0.0.1:" + port + "/";
        }

        @Override
        public String checkUrl(String url) {
            if (url != null && url.startsWith(prefix)) {
                return null;
            }
            return "测试策略只放行本地对照服务 " + prefix;
        }

        @Override
        public String acquire() {
            return null;
        }
    }

    private static final class OfflineSearchProvider implements SearchProvider {
        @Override
        public String name() {
            return "offline-test";
        }

        @Override
        public boolean isReady() {
            return false;
        }

        @Override
        public String unavailableHint() {
            return "offline test provider";
        }

        @Override
        public List<SearchResult> search(String query, int topK) {
            return List.of();
        }
    }
}
