package com.simplecli.cli;

import com.simplecli.agent.ExecutionOutcome;
import com.simplecli.runtime.task.DurableTask;
import com.simplecli.runtime.task.DurableTaskManager;
import com.simplecli.runtime.task.TaskStatus;
import com.simplecli.snapshot.PendingDirectoryInspector;
import com.simplecli.snapshot.SessionTreeTestSupport;
import com.simplecli.snapshot.WorkspaceActivityAccess;
import com.simplecli.snapshot.WorkspaceRestoreService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/** 任务 B 验收：CLI、后台 Worker 与 HTTP 共用同一待恢复目录判定（B01–B06 入口一致性）。 */
class PendingDirectoryEntryTest {
    private static final String PROMPT = "请读取 README.md 并总结内容";

    @TempDir
    Path tempDir;

    private SessionTreeTestSupport.PropertySandbox props;
    private final List<SessionTreeTestSupport.Harness> harnesses = new ArrayList<>();

    @BeforeEach
    void setUp() {
        props = new SessionTreeTestSupport.PropertySandbox(tempDir);
        props.set("user.home", tempDir.resolve("home").toString());
        props.set("simplecli.log.dir", Path.of("target", "pending-directory-test-logs")
                .toAbsolutePath().toString());
        props.set("simplecli.task.dir", tempDir.resolve("tasks").toString());
        props.set("simplecli.memory.auto.extract.enabled", "false");
        props.set("simplecli.command.sandbox", "off");
        props.set("simplecli.react.hard.max.iterations", "10");
        props.set("simplecli.react.token.budget", "1000000");
        props.set("simplecli.react.stagnation.window", "5");
        WorkspaceRestoreService.resetTestHooks();
    }

    @AfterEach
    void tearDown() {
        WorkspaceRestoreService.resetTestHooks();
        for (SessionTreeTestSupport.Harness harness : harnesses) {
            harness.close();
        }
        props.close();
    }

    private Path project(String name) throws IOException {
        return Files.createDirectories(tempDir.resolve(name));
    }

    private SessionTreeTestSupport.Harness harness(Path project, String sessionId) throws Exception {
        SessionTreeTestSupport.Harness harness = new SessionTreeTestSupport.Harness(
                project, tempDir.resolve("history"), sessionId);
        harnesses.add(harness);
        return harness;
    }

    private WorkspaceRestoreService service(SessionTreeTestSupport.Harness h) {
        return new WorkspaceRestoreService(h.project, h.snapshotService,
                tempDir.resolve("private"), 1500, 800);
    }

    private static Path pendingDir(Path project) {
        return project.resolve(".simplecli/session-tree/pending");
    }

    private static String cliState(Path project, String sessionId,
                                   List<SessionTreeTestSupport.Harness> harnesses, Path tempDir)
            throws Exception {
        SessionTreeTestSupport.Harness h = new SessionTreeTestSupport.Harness(
                project, tempDir.resolve("history"), sessionId);
        harnesses.add(h);
        return new WorkspaceRestoreService(project, h.snapshotService,
                tempDir.resolve("private"), 1500, 800).listPendingOverview().state().name();
    }

    private static void assertHttpDenied(Path project) throws Exception {
        assertNotNull(WorkspaceRecoveryGate.checkProjectRoot(project),
                "HTTP 入口磁盘检查应拒绝");
        SessionTreeTestSupport.FakeLlm llm = new SessionTreeTestSupport.FakeLlm();
        ExecutionOutcome outcome = HeadlessTaskEntry.runHeadlessTask(PROMPT, llm, project);
        assertEquals(ExecutionOutcome.Reason.EXECUTION_ERROR, outcome.reason(),
                outcome.displayContent());
        assertTrue(llm.requests.isEmpty(), "被拒的 HTTP 任务不得调用模型");
    }

    private static void assertHttpAllowed(Path project) throws Exception {
        assertNull(WorkspaceRecoveryGate.checkProjectRoot(project),
                "HTTP 入口磁盘检查应放行干净项目");
        SessionTreeTestSupport.FakeLlm llm = new SessionTreeTestSupport.FakeLlm();
        llm.enqueue(List.of(SessionTreeTestSupport.answer("完成")));
        ExecutionOutcome outcome = HeadlessTaskEntry.runHeadlessTask(PROMPT, llm, project);
        assertEquals(ExecutionOutcome.Reason.COMPLETED, outcome.reason(), outcome.displayContent());
        assertEquals(1, llm.requests.size(), "放行后应恰好调用一次模型");
    }

    /** 后台 Worker：用独立写入者预置任务，再观察绑定 workspaceRoot 的管理器是否领取。 */
    private static int backgroundAttempt(Path project, Path db, long waitMs) throws Exception {
        AtomicInteger executions = new AtomicInteger();
        DurableTask task;
        try (DurableTaskManager writer = new DurableTaskManager(
                db, prompt -> ExecutionOutcome.completed("writer-unused"), 1)) {
            task = writer.enqueue("background-probe");
        }
        DurableTaskManager manager = new DurableTaskManager(db, prompt -> {
            executions.incrementAndGet();
            return ExecutionOutcome.completed("bg:" + prompt);
        }, 1);
        try {
            manager.setWorkspaceRoot(project);
            manager.start();
            Thread.sleep(waitMs);
            DurableTask latest = manager.find(task.id()).orElseThrow();
            assertEquals(TaskStatus.ENQUEUED, latest.status(), "后台不得领取被拒绝的任务");
            assertEquals(0, executions.get(), "后台不得执行被拒绝的任务");
        } finally {
            manager.close();
        }
        return executions.get();
    }

    private static void backgroundRunsOnce(Path project, Path db) throws Exception {
        AtomicInteger executions = new AtomicInteger();
        DurableTask task;
        try (DurableTaskManager writer = new DurableTaskManager(
                db, prompt -> ExecutionOutcome.completed("writer-unused"), 1)) {
            task = writer.enqueue("background-allowed");
        }
        DurableTaskManager manager = new DurableTaskManager(db, prompt -> {
            executions.incrementAndGet();
            return ExecutionOutcome.completed("bg:" + prompt);
        }, 1);
        try {
            manager.setWorkspaceRoot(project);
            manager.start();
            DurableTask done = awaitTerminal(manager, task.id(), 4000);
            assertEquals(TaskStatus.COMPLETED, done.status());
            assertEquals("bg:background-allowed", done.result());
            assertEquals(1, executions.get());
        } finally {
            manager.close();
        }
    }

    private static DurableTask awaitTerminal(DurableTaskManager manager, String id, long timeoutMs)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            DurableTask task = manager.find(id).orElse(null);
            if (task != null && task.terminal()) {
                return task;
            }
            Thread.sleep(10);
        }
        fail("任务未在 " + timeoutMs + "ms 内结束: " + id);
        return null;
    }

    private static Map<String, String> fingerprint(Path root) throws IOException {
        Map<String, String> result = new TreeMap<>();
        if (!Files.exists(root)) {
            return result;
        }
        try (var walk = Files.walk(root)) {
            for (Path path : walk.toList()) {
                String relative = root.relativize(path).toString().replace('\\', '/');
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    result.put(relative + "/", "DIR");
                } else if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    result.put(relative, java.util.Base64.getEncoder().encodeToString(Files.readAllBytes(path)));
                }
            }
        }
        return result;
    }

    private static boolean createDirectoryLink(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
            return Files.exists(link, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException | UnsupportedOperationException | SecurityException first) {
            if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
                return false;
            }
            try {
                String script = "New-Item -ItemType Junction -Path '"
                        + link.toAbsolutePath().toString().replace("'", "''") + "' -Target '"
                        + target.toAbsolutePath().toString().replace("'", "''") + "' | Out-Null";
                Process process = new ProcessBuilder("powershell", "-NoProfile", "-Command", script)
                        .redirectErrorStream(true).start();
                boolean finished = process.waitFor(20, TimeUnit.SECONDS);
                if (!finished) {
                    process.destroyForcibly();
                    return false;
                }
                return process.exitValue() == 0 && Files.exists(link, LinkOption.NOFOLLOW_LINKS);
            } catch (IOException | InterruptedException unsupported) {
                if (unsupported instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                return false;
            }
        }
    }

    // B01：各级缺失、正常空目录 -> CLI / 后台 / HTTP 结论一致且不创建受控目录。
    @Test
    void b01MissingAndEmptyDirectoriesAgreeAcrossCliBackgroundAndHttp() throws Exception {
        // 缺失
        Path absent = project("b01-absent");
        assertEquals(PendingDirectoryInspector.DirectoryStatus.NOT_CREATED,
                new PendingDirectoryInspector(absent).inspect().status());
        assertNull(WorkspaceActivityAccess.diskAdmissionDeniedReason(absent));
        assertNull(WorkspaceRecoveryGate.checkProjectRoot(absent));
        assertEquals("CLEAN", cliState(absent, "s-b01-absent", harnesses, tempDir));
        assertFalse(Files.exists(absent.resolve(".simplecli")), "只读检查不得创建 .simplecli 目录");

        backgroundRunsOnce(absent, tempDir.resolve("b01-absent.db"));
        assertFalse(Files.exists(pendingDir(absent)), "后台准入检查不得创建待恢复目录");
        assertHttpAllowed(absent);
        assertFalse(Files.exists(pendingDir(absent)), "HTTP 检查不得创建待恢复目录");

        // 空目录（放行）
        Path empty = project("b01-empty-allowed");
        Files.createDirectories(pendingDir(empty));
        assertEquals(PendingDirectoryInspector.DirectoryStatus.EMPTY,
                new PendingDirectoryInspector(empty).inspect().status());
        assertNull(WorkspaceActivityAccess.diskAdmissionDeniedReason(empty));
        assertNull(WorkspaceRecoveryGate.checkProjectRoot(empty));
        assertEquals("CLEAN", cliState(empty, "s-b01-empty", harnesses, tempDir));
        backgroundRunsOnce(empty, tempDir.resolve("b01-empty.db"));
        assertHttpAllowed(empty);
        try (var entries = Files.list(pendingDir(empty))) {
            assertEquals(0, entries.count(), "只读判断不得在空目录留下文件");
        }
    }

    // B02：三层路径分别替换成普通文件 -> CLI、后台、HTTP 全部拒绝，后台不领取，HTTP 零模型调用。
    @Test
    void b02RegularFileAtEachLevelRejectedByCliBackgroundAndHttp() throws Exception {
        String[] labels = {".simplecli", ".simplecli/session-tree", ".simplecli/session-tree/pending"};
        for (int level = 0; level < 3; level++) {
            Path project = project("b02-level-" + level);
            Path simplecli = project.resolve(".simplecli");
            Path sessionTree = simplecli.resolve("session-tree");
            Path pending = sessionTree.resolve("pending");
            Path file;
            switch (level) {
                case 0 -> file = simplecli;
                case 1 -> {
                    Files.createDirectories(simplecli);
                    file = sessionTree;
                }
                default -> {
                    Files.createDirectories(sessionTree);
                    file = pending;
                }
            }
            Files.writeString(file, "not a directory\n", StandardCharsets.UTF_8);

            PendingDirectoryInspector.Inspection inspection = new PendingDirectoryInspector(project).inspect();
            assertEquals(PendingDirectoryInspector.DirectoryStatus.UNVERIFIABLE, inspection.status());
            assertTrue(inspection.failureDiagnostic().contains(labels[level]),
                    inspection.failureDiagnostic());
            assertNotNull(WorkspaceActivityAccess.diskAdmissionDeniedReason(project));
            String denial = WorkspaceRecoveryGate.checkProjectRoot(project);
            assertNotNull(denial, "level=" + level);
            assertTrue(denial.contains("无法确认"), denial);
            assertEquals("FAILED", cliState(project, "s-b02-" + level, harnesses, tempDir));

            assertHttpDenied(project);
            backgroundAttempt(project, tempDir.resolve("b02-" + level + ".db"), 500);
            assertEquals("not a directory\n", Files.readString(file),
                    "拒绝路径不得修改或删除类型不符的层级");
        }
    }

    // B03（入口一致性）：目录联接/链接指向非空目标时，HTTP 与后台拒绝且不读取目标里的记录。
    @Test
    void b03DirectoryLinkRejectedByHttpAndBackgroundWithoutReadingTargetRecords() throws Exception {
        Path project = project("b03-link");
        Files.createDirectories(project.resolve(".simplecli/session-tree"));
        Path target = Files.createDirectories(tempDir.resolve("b03-target"));
        Path leaked = target.resolve("leaked.json");
        Files.writeString(leaked, "{\"operationId\":\"leaked\"}", StandardCharsets.UTF_8);
        Path link = pendingDir(project);
        Assumptions.assumeTrue(createDirectoryLink(link, target),
                "当前环境无法创建目录链接/联接");
        Assumptions.assumeTrue(Files.isSymbolicLink(link)
                        || com.simplecli.snapshot.SnapshotPathPolicy.isSymlinkOrReparse(link),
                "未构造出被识别为链接/联接的路径");

        String denial = WorkspaceRecoveryGate.checkProjectRoot(project);
        assertNotNull(denial);
        assertFalse(denial.contains("leaked"), "拒绝原因不得读取链接目标里的记录名: " + denial);
        assertTrue(denial.contains(".simplecli/session-tree/pending"), denial);
        assertHttpDenied(project);
        byte[] leakedBefore = Files.readAllBytes(leaked);
        backgroundAttempt(project, tempDir.resolve("b03-link.db"), 600);
        assertArrayEquals(leakedBefore, Files.readAllBytes(leaked),
                "拒绝判定不得修改或清理链接目标里的记录");
        assertEquals("FAILED", cliState(project, "s-b03-link", harnesses, tempDir));
    }

    // B04（入口一致性）：合法/损坏 JSON、目录/残留在目录层保守拒绝，HTTP/后台零执行且不自动删除。
    @Test
    void b04PendingEntriesRejectedByHttpAndBackgroundWithoutDeletion() throws Exception {
        Path project = project("b04-entries");
        Path pending = Files.createDirectories(pendingDir(project));
        Files.writeString(pending.resolve("valid.json"), "{}", StandardCharsets.UTF_8);
        Files.writeString(pending.resolve("corrupt.json"), "{broken", StandardCharsets.UTF_8);
        Files.createDirectories(pending.resolve("dir.json"));
        Files.writeString(pending.resolve("residual.tmp"), "keep me\n", StandardCharsets.UTF_8);
        Map<String, String> before = fingerprint(project);

        String denial = WorkspaceRecoveryGate.checkProjectRoot(project);
        assertNotNull(denial);
        assertTrue(denial.contains("valid.json"), denial);
        assertTrue(denial.contains("corrupt.json"), denial);
        assertTrue(denial.contains("dir.json"), denial);
        assertTrue(denial.contains("residual.tmp"), denial);
        assertHttpDenied(project);
        backgroundAttempt(project, tempDir.resolve("b04-entries.db"), 600);
        assertEquals(before, fingerprint(project), "检查与拒绝不得删除或改写任何条目");
        assertEquals("FAILED", cliState(project, "s-b04-entries", harnesses, tempDir));
    }

    // B05（入口一致性）：目录列举/枚举注入失败被 HTTP 与后台视为无法确认，不当成空目录。
    @Test
    void b05ListingAndEnumerationFailuresRejectedByHttpAndBackground() throws Exception {
        Path listingFail = project("b05-listing");
        Files.createDirectories(pendingDir(listingFail));
        WorkspaceRestoreService.testPendingListingFailureHook = () -> new IOException("denied by listing hook");
        try {
            String denial = WorkspaceRecoveryGate.checkProjectRoot(listingFail);
            assertNotNull(denial);
            assertTrue(denial.contains("无法确认"), denial);
            assertHttpDenied(listingFail);
            backgroundAttempt(listingFail, tempDir.resolve("b05-listing.db"), 500);
        } finally {
            WorkspaceRestoreService.resetTestHooks();
        }

        Path enumFail = project("b05-enum");
        Path pending = Files.createDirectories(pendingDir(enumFail));
        Files.writeString(pending.resolve("a.json"), "{}", StandardCharsets.UTF_8);
        Files.writeString(pending.resolve("b.json"), "{}", StandardCharsets.UTF_8);
        WorkspaceRestoreService.testPendingEnumerationEntryHook = entry -> {
            if (entry.getFileName().toString().equals("b.json")) {
                throw new DirectoryIteratorException(new IOException("mid enumeration by hook"));
            }
        };
        try {
            String denial = WorkspaceRecoveryGate.checkProjectRoot(enumFail);
            assertNotNull(denial);
            assertTrue(denial.contains("无法确认"), denial);
            assertHttpDenied(enumFail);
            backgroundAttempt(enumFail, tempDir.resolve("b05-enum.db"), 500);
            assertTrue(Files.exists(pending.resolve("a.json")));
            assertTrue(Files.exists(pending.resolve("b.json")));
        } finally {
            WorkspaceRestoreService.resetTestHooks();
        }
    }

    // B06：运行期新增记录只暂停对应项目根；处理后恢复，另一个根始终可被后台与 HTTP 使用。
    @Test
    void b06RuntimeRecordPausesOnlyItsOwnRootForBackgroundAndHttp() throws Exception {
        Path first = project("b06-first");
        Path second = project("b06-second");
        Path firstDb = tempDir.resolve("b06-first.db");
        Path secondDb = tempDir.resolve("b06-second.db");
        AtomicInteger firstRuns = new AtomicInteger();
        AtomicInteger secondRuns = new AtomicInteger();
        CountDownLatch secondStarted = new CountDownLatch(1);
        DurableTaskManager firstManager = new DurableTaskManager(firstDb, prompt -> {
            firstRuns.incrementAndGet();
            return ExecutionOutcome.completed("first:" + prompt);
        }, 1);
        DurableTaskManager secondManager = new DurableTaskManager(secondDb, prompt -> {
            secondRuns.incrementAndGet();
            secondStarted.countDown();
            return ExecutionOutcome.completed("second:" + prompt);
        }, 1);
        DurableTask firstTask;
        DurableTask secondTask;
        try {
            firstManager.setWorkspaceRoot(first);
            secondManager.setWorkspaceRoot(second);
            firstManager.start();
            secondManager.start();
            assertNull(WorkspaceRecoveryGate.checkProjectRoot(first));
            assertNull(WorkspaceRecoveryGate.checkProjectRoot(second));

            // 运行期间第一个项目根出现新的待恢复记录。
            Path latePending = Files.createDirectories(pendingDir(first)).resolve("late.json");
            Files.writeString(latePending, "{}", StandardCharsets.UTF_8);
            String denial = WorkspaceRecoveryGate.checkProjectRoot(first);
            assertNotNull(denial);
            assertTrue(denial.contains("late.json"), denial);
            assertNull(WorkspaceRecoveryGate.checkProjectRoot(second), "另一个根不得被误阻塞");

            try (DurableTaskManager writerFirst = new DurableTaskManager(
                    firstDb, prompt -> ExecutionOutcome.completed("unused"), 1);
                 DurableTaskManager writerSecond = new DurableTaskManager(
                         secondDb, prompt -> ExecutionOutcome.completed("unused"), 1)) {
                firstTask = writerFirst.enqueue("first-blocked");
                secondTask = writerSecond.enqueue("second-allowed");
            }
            assertTrue(secondStarted.await(5, TimeUnit.SECONDS), "未阻塞的第二个根应领取任务");
            DurableTask secondDone = awaitTerminal(secondManager, secondTask.id(), 3000);
            assertEquals(TaskStatus.COMPLETED, secondDone.status());
            Thread.sleep(700);
            assertEquals(0, firstRuns.get(), "有运行期待恢复记录的根不得执行后台任务");
            assertEquals(TaskStatus.ENQUEUED, firstManager.find(firstTask.id()).orElseThrow().status());
            assertEquals(1, secondRuns.get());

            assertHttpDenied(first);
            assertHttpAllowed(second);

            // 完成处理（记录被确认收尾清理）后，无需重启即可恢复。
            Files.delete(latePending);
            assertNull(WorkspaceRecoveryGate.checkProjectRoot(first));
            DurableTask firstDone = awaitTerminal(firstManager, firstTask.id(), 4000);
            assertEquals(TaskStatus.COMPLETED, firstDone.status());
            assertEquals(1, firstRuns.get(), "恢复后只执行一次");
            assertEquals("CLEAN", cliState(first, "s-b06-first", harnesses, tempDir));
            assertEquals("CLEAN", cliState(second, "s-b06-second", harnesses, tempDir));
            assertHttpAllowed(first);
        } finally {
            firstManager.close();
            secondManager.close();
        }
        assertNull(WorkspaceActivityAccess.diskAdmissionDeniedReason(first));
        assertNull(WorkspaceActivityAccess.diskAdmissionDeniedReason(second));
    }
}
