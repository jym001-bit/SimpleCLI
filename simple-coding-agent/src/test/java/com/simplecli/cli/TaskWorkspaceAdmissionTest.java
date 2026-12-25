package com.simplecli.cli;

import com.simplecli.agent.ExecutionOutcome;
import com.simplecli.history.SessionTreeIndex;
import com.simplecli.runtime.task.DurableTask;
import com.simplecli.runtime.task.DurableTaskManager;
import com.simplecli.runtime.task.TaskStatus;
import com.simplecli.snapshot.SessionTreeTestSupport;
import com.simplecli.snapshot.WorkspaceActivityAccess;
import com.simplecli.snapshot.WorkspaceRestorePlanner;
import com.simplecli.snapshot.WorkspaceRestoreService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 工作区恢复可靠性改造 R11、R12：后台任务等待检查通过、动态阻塞和恢复后继续。 */
class TaskWorkspaceAdmissionTest {
    private static final String PROMPT = "请读取 README.md 并总结内容";

    @TempDir
    Path tempDir;

    private SessionTreeTestSupport.PropertySandbox props;
    private final List<SessionTreeTestSupport.Harness> harnesses = new ArrayList<>();

    @BeforeEach
    void setUp() {
        props = new SessionTreeTestSupport.PropertySandbox(tempDir);
        props.set("user.home", tempDir.resolve("home").toString());
        props.set("simplecli.log.dir", Path.of("target", "workspace-recovery-hardening-test-logs")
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

    private SessionTreeTestSupport.Harness harness(Path project, String sessionId) throws Exception {
        SessionTreeTestSupport.Harness harness = new SessionTreeTestSupport.Harness(
                project, tempDir.resolve("history"), sessionId);
        harnesses.add(harness);
        return harness;
    }

    private WorkspaceRestoreService service(SessionTreeTestSupport.Harness h) {
        return new WorkspaceRestoreService(h.project, h.snapshotService,
                tempDir.resolve("private"), 1200, 600);
    }

    private static Path project(Path tempDir, String name) throws IOException {
        return Files.createDirectories(tempDir.resolve(name));
    }

    private static Path pendingFile(Path project, String opId) {
        return project.resolve(".simplecli/session-tree/pending").resolve(opId + ".json");
    }

    private String interruptedPending(Path project, String sessionId) throws Exception {
        Files.writeString(project.resolve("b.txt"), "base\n", StandardCharsets.UTF_8);
        SessionTreeTestSupport.Harness h = harness(project, sessionId);
        h.writeTurn("A", "b.txt", "A\n");
        SessionTreeIndex.NodeRef a = h.lastNode;
        h.writeTurn("B", "b.txt", "B\n");
        WorkspaceRestoreService restore = service(h);
        WorkspaceRestorePlanner.Plan plan = restore.preview(h.index(), a);
        assertTrue(plan.executable(), plan.previewText());
        AtomicReference<String> opId = new AtomicReference<>();
        WorkspaceRestoreService.testAfterFileAppliedHook = (op, path) -> {
            opId.set(op);
            throw new WorkspaceRestoreService.SimulatedCrash("interrupt after apply");
        };
        try {
            assertThrows(WorkspaceRestoreService.SimulatedCrash.class, () -> restore.apply(h.agent, plan));
        } finally {
            WorkspaceRestoreService.resetTestHooks();
        }
        assertNotNull(opId.get());
        assertTrue(Files.exists(pendingFile(project, opId.get())));
        return opId.get();
    }

    private static DurableTask awaitStatus(DurableTaskManager manager, String id, TaskStatus status)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        DurableTask latest = null;
        while (System.nanoTime() < deadline) {
            latest = manager.find(id).orElse(null);
            if (latest != null && latest.status() == status) {
                return latest;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("任务未进入状态 " + status + ": " + latest);
    }

    private static int workerThreads() {
        int count = 0;
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.isAlive() && thread.getName().startsWith("simplecli-task-worker")) {
                count++;
            }
        }
        return count;
    }

    // R11：队列预置任务 + 暂停启动扫描，三种结论下检查期间零领取/零模型/零写入；仅 CLEAN 后执行一次。
    @Test
    void r11PreQueuedTasksWaitForScanAndRunOnceOnlyAfterClean() throws Exception {
        for (String expected : List.of("CLEAN", "PENDING", "FAILED")) {
            Path project = project(tempDir, "r11-" + expected.toLowerCase());
            String pendingOp = expected.equals("PENDING")
                    ? interruptedPending(project, "s-r11-pending") : null;
            Path db = tempDir.resolve("tasks-r11-" + expected.toLowerCase() + ".db");
            AtomicInteger executions = new AtomicInteger();
            SessionTreeTestSupport.FakeLlm llm = new SessionTreeTestSupport.FakeLlm();
            llm.enqueue(List.of(SessionTreeTestSupport.answer("完成一"),
                    SessionTreeTestSupport.answer("完成二")));
            DurableTaskManager manager = new DurableTaskManager(db, prompt -> {
                executions.incrementAndGet();
                try {
                    Files.writeString(project.resolve("ran-" + executions.get() + ".txt"), "ran\n",
                            StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
                return HeadlessTaskEntry.runHeadlessTask(prompt, llm, project);
            }, 1);
            ExecutorService executor = Executors.newSingleThreadExecutor();
            CountDownLatch releaseScan = new CountDownLatch(1);
            try {
                // 启动前预置一条 SQLite 队列记录。
                DurableTask queued = manager.enqueue(PROMPT);
                assertEquals(TaskStatus.ENQUEUED, queued.status());
                manager.setWorkspaceRoot(project);
                manager.blockAdmission("启动工作区检查进行中，后台任务暂停领取");
                CountDownLatch scanEntered = new CountDownLatch(1);
                WorkspaceRestoreService.testBeforePendingScanHook = () -> {
                    scanEntered.countDown();
                    try {
                        assertTrue(releaseScan.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                };
                if (expected.equals("FAILED")) {
                    WorkspaceRestoreService.testPendingListingFailureHook =
                            () -> new IOException("permission denied in test");
                }
                manager.start();
                SessionTreeTestSupport.Harness h = harness(project, "s-r11-scan-" + expected.toLowerCase());
                WorkspaceRestoreService restore = service(h);
                Future<WorkspaceRestoreService.ScanResult> future =
                        executor.submit(() -> restore.scanPendingOnStartup(h.agent));
                assertTrue(scanEntered.await(5, TimeUnit.SECONDS), "扫描应在暂停点等待");

                // 检查尚未完成：Worker 不得 claimNext、不得调用模型、不得写文件。
                Thread.sleep(300);
                assertEquals(0, executions.get(), expected + " 检查期间不得执行任务");
                assertEquals(0, llm.requests.size(), expected + " 检查期间不得调用模型");
                assertFalse(Files.exists(project.resolve("ran-1.txt")), expected + " 检查期间不得写文件");
                assertEquals(TaskStatus.ENQUEUED, manager.find(queued.id()).orElseThrow().status());

                releaseScan.countDown();
                WorkspaceRestoreService.ScanResult scan = future.get(5, TimeUnit.SECONDS);
                WorkspaceActivityAccess.WorkspaceActivityView view =
                        WorkspaceActivityAccess.forProject(project);
                assertEquals(WorkspaceActivityAccess.ScanState.valueOf(expected), view.scanState(),
                        expected + " scan output=" + scan.output());
                // 模拟 InteractiveCliSession.applyTaskAdmission：只有 CLEAN 才开闸。
                if (view.admissionDeniedReason() == null || view.admissionDeniedReason().isBlank()) {
                    manager.openAdmission();
                }
                if (expected.equals("CLEAN")) {
                    DurableTask done = awaitStatus(manager, queued.id(), TaskStatus.COMPLETED);
                    assertEquals(ExecutionOutcome.Reason.COMPLETED, done.reason());
                    assertEquals(1, executions.get(), "CLEAN 后只能执行一次");
                    assertEquals(1, llm.requests.size());
                    assertTrue(Files.exists(project.resolve("ran-1.txt")));
                } else {
                    Thread.sleep(400);
                    assertEquals(0, executions.get(), expected + " 不得执行任务");
                    assertEquals(0, llm.requests.size(), expected + " 不得调用模型");
                    assertEquals(TaskStatus.ENQUEUED, manager.find(queued.id()).orElseThrow().status());
                    assertThrows(IllegalStateException.class, () -> manager.enqueue(PROMPT),
                            "阻塞期间新增任务应被拒绝并给出恢复提示");
                    // 修复问题后无需重启：PENDING 走显式撤销，FAILED 修复故障后重扫。
                    if (expected.equals("PENDING")) {
                        WorkspaceRestoreService.UndoPreview preview = restore.previewUndo(pendingOp);
                        assertTrue(preview.allowed(), preview.render());
                        WorkspaceRestoreService.ApplyResult undo = restore.recoverPendingWithUndo(
                                h.agent, pendingOp, preview.confirmation());
                        assertTrue(undo.success(), undo.message());
                    } else {
                        WorkspaceRestoreService.resetTestHooks();
                    }
                    restore.scanPendingOnStartup(h.agent);
                    assertEquals(WorkspaceActivityAccess.ScanState.CLEAN,
                            WorkspaceActivityAccess.forProject(project).scanState());
                    manager.openAdmission();
                    awaitStatus(manager, queued.id(), TaskStatus.COMPLETED);
                    assertEquals(1, executions.get(), expected + " 修复后只执行一次");
                    assertEquals(1, llm.requests.size());
                }
            } finally {
                releaseScan.countDown();
                WorkspaceRestoreService.resetTestHooks();
                manager.close();
                executor.shutdownNow();
                executor.awaitTermination(2, TimeUnit.SECONDS);
            }
        }
    }

    private static void assertNullAdmission(Path project) {
        assertEquals(null, WorkspaceActivityAccess.admissionDeniedReason(project));
    }

    // R12：Worker 已启动后出现新未决操作；暂停领取、查询/取消正常、无重复执行/重复启动。
    @Test
    void r12WorkerDetectsNewPendingPausesClaimsAndResumesWithoutDuplicateStartup() throws Exception {
        Path project = project(tempDir, "r12");
        Files.writeString(project.resolve("README.md"), "readme\n", StandardCharsets.UTF_8);
        Path db = tempDir.resolve("tasks-r12.db");
        AtomicInteger executions = new AtomicInteger();
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        SessionTreeTestSupport.FakeLlm llm = new SessionTreeTestSupport.FakeLlm();
        llm.enqueue(List.of(SessionTreeTestSupport.answer("完成一"),
                SessionTreeTestSupport.answer("完成二")));
        DurableTaskManager manager = new DurableTaskManager(db, prompt -> {
            int run = executions.incrementAndGet();
            if (run == 1) {
                firstEntered.countDown();
                try {
                    assertTrue(releaseFirst.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            return HeadlessTaskEntry.runHeadlessTask(prompt, llm, project);
        }, 1);
        try {
            manager.setWorkspaceRoot(project);
            manager.start();
            assertTrue(manager.admissionEverOpened() || !manager.admissionBlocked());
            DurableTask first = manager.enqueue(PROMPT);
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS), "第一条任务应开始执行");
            // 趁第一条占着唯一 Worker：预置第二、第三条任务，然后显式暂停领取。
            DurableTask second = manager.enqueue(PROMPT);
            DurableTask third = manager.enqueue(PROMPT);
            manager.blockAdmission("测试暂停领取");
            releaseFirst.countDown();
            awaitStatus(manager, first.id(), TaskStatus.COMPLETED);
            assertEquals(1, executions.get());
            assertEquals(TaskStatus.ENQUEUED, manager.find(second.id()).orElseThrow().status());
            assertEquals(TaskStatus.ENQUEUED, manager.find(third.id()).orElseThrow().status());
            int threadsAfterStart = workerThreads();
            assertEquals(1, threadsAfterStart, "单 Worker 管理器只应有一个工作线程");

            // Worker 已启动后产生新未决操作：此时即使重新开闸，磁盘复核也会拦住新领取。
            String pendingOp = interruptedPending(project, "s-r12");
            manager.openAdmission();
            Thread.sleep(500);
            assertEquals(1, executions.get(), "出现新待恢复记录后不得领取新任务");
            assertEquals(1, llm.requests.size());
            assertEquals(TaskStatus.ENQUEUED, manager.find(third.id()).orElseThrow().status());

            // 阻塞期间查询、取消正常；取消的任务不执行。
            assertEquals(3, manager.list(10).size());
            assertTrue(manager.cancel(second.id()), "阻塞期间应可取消排队任务");
            assertEquals(TaskStatus.CANCELED, manager.find(second.id()).orElseThrow().status());
            assertThrows(IllegalStateException.class, () -> manager.enqueue(PROMPT));
            Thread.sleep(300);
            assertEquals(1, executions.get());

            // 修复未决记录并重扫：重复 rescan/start/openAdmission 不重复启动、不重复执行。
            SessionTreeTestSupport.Harness h = harness(project, "s-r12-recover");
            WorkspaceRestoreService restore = service(h);
            WorkspaceRestoreService.UndoPreview preview = restore.previewUndo(pendingOp);
            assertTrue(preview.allowed(), preview.render());
            WorkspaceRestoreService.ApplyResult undo = restore.recoverPendingWithUndo(
                    h.agent, pendingOp, preview.confirmation());
            assertTrue(undo.success(), undo.message());
            restore.scanPendingOnStartup(h.agent);
            restore.scanPendingOnStartup(h.agent);
            manager.start();
            manager.openAdmission();
            assertEquals(threadsAfterStart, workerThreads(), "重复 rescan/start 不得重复建线程池");
            DurableTask thirdDone = awaitStatus(manager, third.id(), TaskStatus.COMPLETED);
            assertEquals(2, executions.get(), "恢复后第三条任务恰好执行一次");
            assertEquals(2, llm.requests.size());
            assertEquals(TaskStatus.CANCELED, manager.find(second.id()).orElseThrow().status());
            assertEquals(ExecutionOutcome.Reason.COMPLETED, thirdDone.reason());
            assertNullAdmission(project);
            assertEquals(threadsAfterStart, workerThreads());
        } finally {
            releaseFirst.countDown();
            WorkspaceRestoreService.resetTestHooks();
            manager.close();
        }
        assertTrue(manager.awaitRunningTasksExit(2000));
    }
}
