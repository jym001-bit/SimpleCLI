package com.simplecli.snapshot;

import com.simplecli.agent.ExecutionOutcome;
import com.simplecli.history.ConversationLedger;
import com.simplecli.history.SessionTreeIndex;
import com.simplecli.tool.WriteCoordinator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkspaceRestoreFailureTest {
    @TempDir
    Path tempDir;

    private SessionTreeTestSupport.PropertySandbox props;
    private final List<SessionTreeTestSupport.Harness> harnesses = new ArrayList<>();

    @BeforeEach
    void setUp() {
        props = new SessionTreeTestSupport.PropertySandbox(tempDir);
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

    private WorkspaceRestoreService service(SessionTreeTestSupport.Harness h,
                                            long lockTimeout, long idleTimeout) {
        return new WorkspaceRestoreService(h.project, h.snapshotService,
                tempDir.resolve("private"), lockTimeout, idleTimeout);
    }

    private void alignWorkspace(SessionTreeTestSupport.Harness h,
                                SessionTreeIndex.NodeRef target) throws Exception {
        WorkspaceRestoreService restore = service(h, 1500, 800);
        WorkspaceRestorePlanner.Plan plan = restore.preview(h.index(), target);
        assertTrue(plan.executable(), plan.previewText());
        WorkspaceRestoreService.ApplyResult result = restore.apply(h.agent, plan);
        assertTrue(result.success(), result.message());
    }

    private static Path project(Path tempDir, String name) throws IOException {
        return Files.createDirectories(tempDir.resolve(name));
    }

    private static long pendingCount(Path project) throws IOException {
        Path dir = project.resolve(".simplecli/session-tree/pending");
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        try (var list = Files.list(dir)) {
            return list.filter(Files::isRegularFile).count();
        }
    }

    @Test
    void activeTurnBlocksRestoreAndCleanUntilReleasedWithoutDeadlock() throws Exception {
        Path project = project(tempDir, "active-turn");
        Files.writeString(project.resolve("a.txt"), "base\n");
        SessionTreeTestSupport.Harness h = harness(project, "s-active");
        h.writeTurn("A", "a.txt", "A\n");
        SessionTreeIndex.NodeRef a = h.lastNode;
        h.writeTurn("B", "a.txt", "B\n");
        WorkspaceRestoreService restore = service(h, 500, 200);
        WorkspaceRestorePlanner.Plan plan = restore.preview(h.index(), a);
        assertTrue(plan.executable(), plan.previewText());

        CountDownLatch supplierEntered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<String> blockedTurn = executor.submit(() -> h.snapshotService.runTurn(
                    "react", "blocked turn", () -> {
                        supplierEntered.countDown();
                        assertTrue(release.await(5, TimeUnit.SECONDS));
                        return "done";
                    }));
            assertTrue(supplierEntered.await(5, TimeUnit.SECONDS));
            long start = System.nanoTime();
            WorkspaceRestoreService.ApplyResult blocked = restore.apply(h.agent, plan);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertFalse(blocked.success());
            assertTrue(blocked.message().contains("任务") || blocked.message().contains("恢复"),
                    blocked.message());
            assertTrue(elapsedMs < 3000, "should not deadlock: " + elapsedMs);
            assertEquals("B\n", Files.readString(project.resolve("a.txt")));
            assertTrue(h.snapshotService.clean().startsWith("❌"));
            assertTrue(h.snapshotService.cleanConfirmed().startsWith("❌"));
            assertTrue(Files.exists(h.snapshotService.manager().gitDir()));
            assertEquals(0, pendingCount(project));

            release.countDown();
            assertEquals("done", blockedTurn.get(5, TimeUnit.SECONDS));
            h.snapshotService.awaitIdle();
            WorkspaceRestoreService.ApplyResult applied = restore.apply(h.agent, plan);
            assertTrue(applied.success(), applied.message());
            assertEquals("A\n", Files.readString(project.resolve("a.txt")));
            assertEquals(a, h.index().state().baselineNodeRef());
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void concurrentWriteBatchExternalLockHolderAndUnavailableLockRejectWithoutWrites() throws Exception {
        Path project = project(tempDir, "locks");
        Files.writeString(project.resolve("a.txt"), "base\n");
        SessionTreeTestSupport.Harness h = harness(project, "s-locks");
        h.writeTurn("A", "a.txt", "A\n");
        SessionTreeIndex.NodeRef a = h.lastNode;
        h.writeTurn("B", "a.txt", "B\n");
        SessionTreeIndex.NodeRef b = h.lastNode;
        WorkspaceRestoreService restore = service(h, 250, 300);
        WorkspaceRestorePlanner.Plan planA = restore.preview(h.index(), a);
        assertTrue(planA.executable(), planA.previewText());

        // 另一个线程持有严格工作区独占锁（与真实并发写批次同一临界区）。
        CountDownLatch lockEntered = new CountDownLatch(1);
        CountDownLatch releaseLock = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> holder = executor.submit(() -> {
                try {
                    return WriteCoordinator.forRoot(project).withWorkspaceExclusiveLock(1000, () -> {
                        lockEntered.countDown();
                        try {
                            assertTrue(releaseLock.await(5, TimeUnit.SECONDS));
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IOException("interrupted", interrupted);
                        }
                        return "held";
                    });
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });
            assertTrue(lockEntered.await(5, TimeUnit.SECONDS));
            long start = System.nanoTime();
            WorkspaceRestoreService.ApplyResult blocked = restore.apply(h.agent, planA);
            assertFalse(blocked.success(), blocked.message());
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 3000);
            assertEquals("B\n", Files.readString(project.resolve("a.txt")));
            assertEquals(0, pendingCount(project));
            releaseLock.countDown();
            holder.get(5, TimeUnit.SECONDS);
        } finally {
            releaseLock.countDown();
            executor.shutdownNow();
        }
        WorkspaceRestoreService.ApplyResult appliedA = restore.apply(h.agent, planA);
        assertTrue(appliedA.success(), appliedA.message());
        assertEquals("A\n", Files.readString(project.resolve("a.txt")));

        // 同一 JVM 中另一个 FileChannel 持有跨进程锁，等价于其他进程持锁。
        WorkspaceRestorePlanner.Plan planB = restore.preview(h.index(), b);
        assertTrue(planB.executable(), planB.previewText());
        Path lockFile = project.resolve(".simplecli/write.lock");
        Files.createDirectories(lockFile.getParent());
        try (FileChannel channel = FileChannel.open(lockFile,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock lock = channel.tryLock()) {
            assertNotNull(lock);
            WorkspaceRestoreService.ApplyResult blockedByOther = restore.apply(h.agent, planB);
            assertFalse(blockedByOther.success(), blockedByOther.message());
            assertEquals("A\n", Files.readString(project.resolve("a.txt")));
            assertEquals(0, pendingCount(project));
        }
        // 单独启动一个 JVM 持有同一个 OS 文件锁；恢复不得走普通写入的锁不可用降级路径。
        String classpath = System.getProperty("surefire.test.class.path",
                System.getProperty("java.class.path"));
        Process holder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classpath, RestoreLockHolder.class.getName(), lockFile.toString())
                .redirectErrorStream(true).start();
        try {
            BufferedReader output = new BufferedReader(new InputStreamReader(holder.getInputStream()));
            assertEquals("HELD", output.readLine(), "独立 JVM 应先持有工作区文件锁");
            WorkspaceRestoreService.ApplyResult blockedByJvm = restore.apply(h.agent, planB);
            assertFalse(blockedByJvm.success(), blockedByJvm.message());
            assertEquals("A\n", Files.readString(project.resolve("a.txt")));
            assertEquals(0, pendingCount(project));
        } finally {
            holder.getOutputStream().close();
            if (!holder.waitFor(5, TimeUnit.SECONDS)) {
                holder.destroyForcibly();
                assertTrue(holder.waitFor(5, TimeUnit.SECONDS), "持锁 JVM 未退出");
            }
        }
        WorkspaceRestoreService.ApplyResult appliedB = restore.apply(h.agent, planB);
        assertTrue(appliedB.success(), appliedB.message());
        assertEquals("B\n", Files.readString(project.resolve("a.txt")));

        // 锁文件不可用：.simplecli 被普通文件占用，严格恢复必须拒绝且不能静默降级。
        Path project2 = project(tempDir, "lock-unavailable");
        Files.writeString(project2.resolve("a.txt"), "base\n");
        SessionTreeTestSupport.Harness h2 = harness(project2, "s-lock-unavailable");
        h2.writeTurn("A", "a.txt", "A\n");
        SessionTreeIndex.NodeRef a2 = h2.lastNode;
        h2.writeTurn("B", "a.txt", "B\n");
        WorkspaceRestoreService restore2 = service(h2, 300, 300);
        WorkspaceRestorePlanner.Plan plan2 = restore2.preview(h2.index(), a2);
        assertTrue(plan2.executable(), plan2.previewText());
        Path simplecli = project2.resolve(".simplecli");
        if (Files.isDirectory(simplecli)) {
            try (var walk = Files.walk(simplecli)) {
                for (Path path : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        }
        Files.writeString(simplecli, "not a directory\n");
        WorkspaceRestoreService.ApplyResult unavailable = restore2.apply(h2.agent, plan2);
        assertFalse(unavailable.success(), unavailable.message());
        assertEquals("B\n", Files.readString(project2.resolve("a.txt")));
        assertTrue(unavailable.message().contains("锁") || unavailable.message().contains("独占"),
                unavailable.message());
    }

    @Test
    void failuresAtSecondFileAndAfterDeleteCompensateAndRetryAppliesOnlyOnce() throws Exception {
        Path project = project(tempDir, "compensate");
        Files.writeString(project.resolve("b.txt"), "base\n");
        SessionTreeTestSupport.Harness h = harness(project, "s-compensate");
        h.writeTurn("A", "b.txt", "A\n");
        SessionTreeIndex.NodeRef a = h.lastNode;
        h.writeTwoTurn("B", "b.txt", "B\n", "z.txt", "B-z\n");
        SessionTreeIndex.NodeRef b = h.lastNode;
        WorkspaceRestoreService restore = service(h, 1000, 500);
        WorkspaceRestorePlanner.Plan plan = restore.preview(h.index(), a);
        assertTrue(plan.executable(), plan.previewText());
        assertEquals(2, plan.changes().size());
        assertEquals("b.txt", plan.changes().get(0).path());
        assertEquals("z.txt", plan.changes().get(1).path());
        assertEquals(WorkspaceRestorePlanner.Action.DELETE, plan.changes().get(1).action());

        // 在第二个文件写入前注入失败：整批反向补偿。
        WorkspaceRestoreService.testBeforeFileApplyHook = (op, path) -> {
            if ("z.txt".equals(path)) {
                throw new RuntimeException("injected before second file");
            }
        };
        WorkspaceRestoreService.ApplyResult beforeSecond = restore.apply(h.agent, plan);
        assertFalse(beforeSecond.success(), beforeSecond.message());
        assertTrue(beforeSecond.compensated(), beforeSecond.message());
        assertEquals("B\n", Files.readString(project.resolve("b.txt")));
        assertEquals("B-z\n", Files.readString(project.resolve("z.txt")));
        assertEquals(b, h.index().selectedRef());
        assertEquals(b, h.index().state().baselineNodeRef());
        assertEquals(0, pendingCount(project));
        WorkspaceRestoreService.resetTestHooks();

        // 删除之后注入失败：删除也必须从私有备份补偿回来。
        WorkspaceRestorePlanner.Plan plan2 = restore.preview(h.index(), a);
        assertTrue(plan2.executable(), plan2.previewText());
        WorkspaceRestoreService.testAfterFileAppliedHook = (op, path) -> {
            if ("z.txt".equals(path)) {
                throw new RuntimeException("injected after delete");
            }
        };
        WorkspaceRestoreService.ApplyResult afterDelete = restore.apply(h.agent, plan2);
        assertFalse(afterDelete.success(), afterDelete.message());
        assertTrue(afterDelete.compensated(), afterDelete.message());
        assertEquals("B\n", Files.readString(project.resolve("b.txt")));
        assertEquals("B-z\n", Files.readString(project.resolve("z.txt")));
        assertEquals(b, h.index().selectedRef());
        assertEquals(b, h.index().state().baselineNodeRef());
        assertEquals(0, pendingCount(project));
        WorkspaceRestoreService.resetTestHooks();

        WorkspaceRestorePlanner.Plan plan3 = restore.preview(h.index(), a);
        assertTrue(plan3.executable(), plan3.previewText());
        WorkspaceRestoreService.ApplyResult success = restore.apply(h.agent, plan3);
        assertTrue(success.success(), success.message());
        assertEquals("A\n", Files.readString(project.resolve("b.txt")));
        assertFalse(Files.exists(project.resolve("z.txt")));
        assertEquals(a, h.index().selectedRef());
        assertEquals(a, h.index().state().baselineNodeRef());
        assertEquals(0, pendingCount(project));

        // 同一计划不能重复应用（基准已变为目标，指纹/基准复核会拒绝）。
        WorkspaceRestoreService.ApplyResult duplicate = restore.apply(h.agent, plan3);
        assertFalse(duplicate.success(), duplicate.message());
        assertEquals("A\n", Files.readString(project.resolve("b.txt")));
        assertFalse(Files.exists(project.resolve("z.txt")));
        assertEquals(a, h.index().selectedRef());
    }

    @Test
    void crashAfterReplaceBeforeProgressIsCleanedIdempotentlyByNewSession() throws Exception {
        Path project = project(tempDir, "crash-replace");
        Files.writeString(project.resolve("b.txt"), "base\n");
        SessionTreeTestSupport.Harness h = harness(project, "s-crash-replace");
        h.writeTurn("A", "b.txt", "A\n");
        SessionTreeIndex.NodeRef a = h.lastNode;
        h.writeTwoTurn("B", "b.txt", "B\n", "c.txt", "B-c\n");
        WorkspaceRestoreService restore = service(h, 1000, 500);
        WorkspaceRestorePlanner.Plan plan = restore.preview(h.index(), a);
        assertTrue(plan.executable(), plan.previewText());
        AtomicReference<String> opId = new AtomicReference<>();
        WorkspaceRestoreService.testAfterFileAppliedHook = (op, path) -> {
            opId.set(op);
            if ("b.txt".equals(path)) {
                throw new WorkspaceRestoreService.SimulatedCrash("crash after replace before progress");
            }
        };
        assertThrows(WorkspaceRestoreService.SimulatedCrash.class, () -> restore.apply(h.agent, plan));
        WorkspaceRestoreService.resetTestHooks();
        assertNotNull(opId.get());
        assertEquals("A\n", Files.readString(project.resolve("b.txt")));
        assertEquals("B-c\n", Files.readString(project.resolve("c.txt")));
        assertEquals(1, pendingCount(project));
        Path pendingFile = project.resolve(".simplecli/session-tree/pending/" + opId.get() + ".json");
        assertTrue(Files.exists(pendingFile));

        // 新会话/新服务启动扫描：发现未提交的待处理操作，阻止新轮次、旧恢复和清理。
        SessionTreeTestSupport.Harness h2 = harness(project, "s-crash-replace-2");
        WorkspaceRestoreService restore2 = service(h2, 1000, 500);
        WorkspaceRestoreService.ScanResult scan = restore2.scanPendingOnStartup(h2.agent);
        assertTrue(scan.hasPending(), scan.output());
        assertTrue(scan.unresolvedOperationIds().contains(opId.get()), scan.output());
        assertTrue(scan.output().contains("b.txt"), scan.output());
        assertTrue(scan.output().contains("私有目录=") || scan.output().contains("PRE_RESTORE="),
                scan.output());

        assertThrows(IOException.class, () -> h2.snapshotService.runTreeTurn(
                "blocked-turn", "blocked", () -> "should not run"));
        assertThrows(IOException.class, () -> h2.snapshotService.restorePreTurn(1));
        assertTrue(h2.snapshotService.clean().startsWith("❌"));
        assertTrue(h2.snapshotService.cleanConfirmed().startsWith("❌"));
        assertTrue(Files.exists(pendingFile));

        WorkspaceRestoreService.ApplyResult unconfirmed =
                restore2.recoverPendingWithUndo(h2.agent, opId.get(), false);
        assertFalse(unconfirmed.success());
        assertEquals("A\n", Files.readString(project.resolve("b.txt")));

        WorkspaceRestoreService.ApplyResult recovered =
                restore2.recoverPendingWithUndo(h2.agent, opId.get(), true);
        assertTrue(recovered.success(), recovered.message());
        assertEquals("B\n", Files.readString(project.resolve("b.txt")));
        assertEquals("B-c\n", Files.readString(project.resolve("c.txt")));
        assertFalse(Files.exists(pendingFile));
        assertEquals(0, pendingCount(project));

        // 二次处理幂等：记录已不存在，不再改文件。
        WorkspaceRestoreService.ApplyResult second =
                restore2.recoverPendingWithUndo(h2.agent, opId.get(), true);
        assertTrue(second.success(), second.message());
        assertEquals("B\n", Files.readString(project.resolve("b.txt")));
        assertEquals("B-c\n", Files.readString(project.resolve("c.txt")));
    }

    @Test
    void crashAfterCommittedCheckpointIsIdempotentlyCleanedWithoutUndo() throws Exception {
        Path project = project(tempDir, "crash-commit");
        Files.writeString(project.resolve("b.txt"), "base\n");
        SessionTreeTestSupport.Harness h = harness(project, "s-crash-commit");
        h.writeTurn("A", "b.txt", "A\n");
        SessionTreeIndex.NodeRef a = h.lastNode;
        h.writeTurn("B", "b.txt", "B\n");
        WorkspaceRestoreService restore = service(h, 1000, 500);
        WorkspaceRestorePlanner.Plan plan = restore.preview(h.index(), a);
        assertTrue(plan.executable(), plan.previewText());
        AtomicReference<String> opId = new AtomicReference<>();
        WorkspaceRestoreService.testAfterCommitHook = op -> {
            opId.set(op);
            throw new WorkspaceRestoreService.SimulatedCrash("crash after committed checkpoint");
        };
        assertThrows(WorkspaceRestoreService.SimulatedCrash.class, () -> restore.apply(h.agent, plan));
        WorkspaceRestoreService.resetTestHooks();
        assertNotNull(opId.get());
        assertEquals("A\n", Files.readString(project.resolve("b.txt")));
        assertEquals(1, pendingCount(project));
        assertTrue(h.index().selectedRef().equals(a));
        assertTrue(h.index().state().baselineNodeRef().equals(a));

        SessionTreeTestSupport.Harness h2 = harness(project, "s-crash-commit-2");
        WorkspaceRestoreService restore2 = service(h2, 1000, 500);
        WorkspaceRestoreService.ScanResult scan = restore2.scanPendingOnStartup(h2.agent);
        assertTrue(scan.pendingOperationIds().isEmpty(), scan.output());
        assertTrue(scan.unresolvedOperationIds().isEmpty(), scan.output());
        assertTrue(scan.output().contains("已提交"), scan.output());
        assertEquals("A\n", Files.readString(project.resolve("b.txt")));
        assertEquals(0, pendingCount(project));

        // 已提交的操作不能被受限撤销反向覆盖。
        WorkspaceRestoreService.ApplyResult undoAttempt =
                restore2.recoverPendingWithUndo(h2.agent, opId.get(), true);
        assertTrue(undoAttempt.success(), undoAttempt.message());
        assertEquals("A\n", Files.readString(project.resolve("b.txt")));
        WorkspaceRestoreService.ScanResult secondScan = restore2.scanPendingOnStartup(h2.agent);
        assertFalse(secondScan.hasPending(), secondScan.output());
    }

    @Test
    void externalEditDuringCompensationIsNeverOverwrittenAndCanBeResolvedExplicitly() throws Exception {
        Path project = project(tempDir, "external-edit");
        Files.writeString(project.resolve("b.txt"), "base\n");
        SessionTreeTestSupport.Harness h = harness(project, "s-external");
        h.writeTurn("A", "b.txt", "A\n");
        SessionTreeIndex.NodeRef a = h.lastNode;
        h.writeTwoTurn("B", "b.txt", "B\n", "c.txt", "B-c\n");
        WorkspaceRestoreService restore = service(h, 1000, 500);
        WorkspaceRestorePlanner.Plan plan = restore.preview(h.index(), a);
        assertTrue(plan.executable(), plan.previewText());
        AtomicReference<String> opId = new AtomicReference<>();
        WorkspaceRestoreService.testAfterFileAppliedHook = (op, path) -> {
            opId.set(op);
            if ("b.txt".equals(path)) {
                try {
                    Files.writeString(project.resolve("b.txt"), "external user edit\n");
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
                throw new RuntimeException("injected failure after external edit");
            }
        };
        WorkspaceRestoreService.ApplyResult result = restore.apply(h.agent, plan);
        WorkspaceRestoreService.resetTestHooks();
        assertFalse(result.success(), result.message());
        assertFalse(result.compensated(), result.message());
        assertNotNull(opId.get());
        assertEquals("external user edit\n", Files.readString(project.resolve("b.txt")));
        assertEquals("B-c\n", Files.readString(project.resolve("c.txt")));
        assertEquals(1, pendingCount(project));

        SessionTreeTestSupport.Harness h2 = harness(project, "s-external-2");
        WorkspaceRestoreService restore2 = service(h2, 1000, 500);
        WorkspaceRestoreService.ScanResult scan = restore2.scanPendingOnStartup(h2.agent);
        assertTrue(scan.unresolvedOperationIds().contains(opId.get()), scan.output());
        assertTrue(scan.output().contains("b.txt"), scan.output());

        WorkspaceRestoreService.ApplyResult undo =
                restore2.recoverPendingWithUndo(h2.agent, opId.get(), true);
        assertFalse(undo.success(), undo.message());
        assertEquals("external user edit\n", Files.readString(project.resolve("b.txt")));
        assertEquals(1, pendingCount(project));

        // 用户确认把外部修改改回原基准后，再次显式处理可安全收尾。
        Files.writeString(project.resolve("b.txt"), "B\n");
        WorkspaceRestoreService.ApplyResult resolved =
                restore2.recoverPendingWithUndo(h2.agent, opId.get(), true);
        assertTrue(resolved.success(), resolved.message());
        assertEquals("B\n", Files.readString(project.resolve("b.txt")));
        assertEquals("B-c\n", Files.readString(project.resolve("c.txt")));
        assertEquals(0, pendingCount(project));
        assertEquals("", WorkspaceActivity.forRoot(project).pendingBlockReason());
    }

    @Test
    void checkpointFailureBeforeWriteCompensatesAndPostWriteExceptionFinishesIdempotently() throws Exception {
        Path project = project(tempDir, "checkpoint-failure");
        Files.writeString(project.resolve("b.txt"), "base\n");
        SessionTreeTestSupport.Harness h = harness(project, "s-checkpoint");
        h.writeTurn("A", "b.txt", "A\n");
        SessionTreeIndex.NodeRef a = h.lastNode;
        h.writeTwoTurn("B", "b.txt", "B\n", "z.txt", "B-z\n");
        SessionTreeIndex.NodeRef b = h.lastNode;
        WorkspaceRestoreService restore = service(h, 1000, 500);

        // 检查点落盘前失败：尚未提交，本次文件改动必须全部补偿。
        WorkspaceRestorePlanner.Plan beforePlan = restore.preview(h.index(), a);
        assertTrue(beforePlan.executable(), beforePlan.previewText());
        assertEquals(2, beforePlan.changes().size());
        WorkspaceRestoreService.testBeforeCheckpointHook = op -> {
            throw new RuntimeException("injected before checkpoint");
        };
        WorkspaceRestoreService.ApplyResult beforeCheckpoint = restore.apply(h.agent, beforePlan);
        assertFalse(beforeCheckpoint.success(), beforeCheckpoint.message());
        assertTrue(beforeCheckpoint.compensated(), beforeCheckpoint.message());
        assertEquals("B\n", Files.readString(project.resolve("b.txt")));
        assertEquals("B-z\n", Files.readString(project.resolve("z.txt")));
        assertEquals(b, h.index().selectedRef());
        assertEquals(b, h.index().state().baselineNodeRef());
        assertEquals(0, pendingCount(project));
        assertFalse(h.ledger.readAll().stream().anyMatch(entry ->
                "view_checkpoint".equals(entry.event()) && "tree_switch".equals(entry.source())));
        WorkspaceRestoreService.resetTestHooks();

        // 检查点已真实落盘但 append 返回异常：按 operationId 复核后收尾，不反向补偿。
        WorkspaceRestorePlanner.Plan afterPlan = restore.preview(h.index(), a);
        assertTrue(afterPlan.executable(), afterPlan.previewText());
        AtomicReference<Boolean> injected = new AtomicReference<>(false);
        ConversationLedger.setTestWriteFailureAfterSuccess(event -> {
            if ("view_checkpoint".equals(event) && injected.compareAndSet(false, true)) {
                return new IOException("injected exception after checkpoint persisted");
            }
            return null;
        });
        WorkspaceRestoreService.ApplyResult afterCheckpoint;
        try {
            afterCheckpoint = restore.apply(h.agent, afterPlan);
        } finally {
            ConversationLedger.setTestWriteFailureAfterSuccess(null);
        }
        assertTrue(injected.get(), "测试钩子必须实际触发一次");
        assertTrue(afterCheckpoint.success(), afterCheckpoint.message());
        assertEquals("A\n", Files.readString(project.resolve("b.txt")));
        assertFalse(Files.exists(project.resolve("z.txt")));
        assertEquals(a, h.index().selectedRef());
        assertEquals(a, h.index().state().baselineNodeRef());
        assertTrue(h.index().state().baselineValid());
        assertEquals(0, pendingCount(project));
        long switchCheckpoints = h.ledger.readAll().stream()
                .filter(entry -> "view_checkpoint".equals(entry.event())
                        && "tree_switch".equals(entry.source()))
                .count();
        assertEquals(1, switchCheckpoints, "已落盘检查点只保留一条，不能重复提交");
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void revertTurnThroughWindowsShortPathRestoresFiles() throws Exception {
        Path real = project(tempDir, "WorkspaceAliasFixture").toRealPath();
        // 用系统生成的 8.3 名称，不假定短名后缀，也不把临时目录拼进命令。
        Process lookup = new ProcessBuilder("cmd.exe", "/d", "/u", "/c",
                "for %I in (WorkspaceAliasFixture) do @echo %~fsI")
                .directory(tempDir.toFile()).start();
        assertTrue(lookup.waitFor(10, TimeUnit.SECONDS));
        assertEquals(0, lookup.exitValue());
        String output = new String(lookup.getInputStream().readAllBytes(), StandardCharsets.UTF_16LE).strip();
        assertFalse(output.isEmpty());
        Path alias = Path.of(output);
        assertTrue(Files.isSameFile(real, alias));
        org.junit.jupiter.api.Assumptions.assumeFalse(real.equals(alias), "此卷未生成 8.3 短路径");

        Files.writeString(real.resolve("a.txt"), "before\n");
        SessionTreeTestSupport.Harness h = harness(alias, "s-short-root");
        h.writeTurn("edit", "a.txt", "after\n");
        assertEquals("after\n", Files.readString(real.resolve("a.txt")));
        String result = h.agent.getToolRegistry().executeTool("revert_turn", "{\"offset\":1}");
        assertEquals("before\n", Files.readString(real.resolve("a.txt")), result);
        assertFalse(h.index().state().baselineValid());
        assertSame(WriteCoordinator.forRoot(real), WriteCoordinator.forRoot(alias));
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void aliasAndRealRootShareOneReentrantWorkspaceLock() throws Exception {
        Path real = project(tempDir, "real");
        Path alias = Files.createSymbolicLink(tempDir.resolve("alias"), real);
        WriteCoordinator first = WriteCoordinator.forRoot(alias);
        WriteCoordinator second = WriteCoordinator.forRoot(real);
        assertSame(first, second);
        assertNotSame(first, WriteCoordinator.forRoot(project(tempDir, "other")));
        assertEquals("done", first.withWorkspaceLock(() -> second.withWorkspaceLock(() -> "done")));
    }

    @Test
    void oldRestoreAndRevertTurnKeepPositioningButInvalidateTreeBaseline() throws Exception {
        Path project = project(tempDir, "legacy");
        Files.writeString(project.resolve("a.txt"), "base\n");
        SessionTreeTestSupport.Harness h = harness(project, "s-legacy");
        h.writeTurn("A", "a.txt", "A\n");
        SessionTreeIndex.NodeRef a = h.lastNode;
        h.writeTurn("B", "a.txt", "B\n");
        SessionTreeIndex.NodeRef b = h.lastNode;
        assertEquals("B\n", Files.readString(project.resolve("a.txt")));

        // 旧 /restore：恢复最近 pre-turn（B 开始前 = A 的文件），不切对话。
        RestoreResult restored = h.snapshotService.restorePreTurn(1);
        assertTrue(restored.success(), restored.formatForCli());
        assertEquals("A\n", Files.readString(project.resolve("a.txt")));
        SessionTreeIndex.TreeState afterOldRestore = h.index().state();
        assertFalse(afterOldRestore.baselineValid());
        assertTrue(afterOldRestore.baselineReason().contains("旧快照恢复"),
                afterOldRestore.baselineReason());
        assertEquals(b, h.index().selectedRef());
        WorkspaceRestoreService restore = service(h, 1000, 500);
        WorkspaceRestorePlanner.Plan blocked = restore.preview(h.index(), a);
        assertFalse(blocked.executable());
        assertTrue(blocked.fatalError().contains("基准"), blocked.fatalError());

        // 新的一轮重新建立可信基准，再用 revert_turn 旧入口回滚。
        h.writeTurn("C", "a.txt", "C\n");
        assertEquals("C\n", Files.readString(project.resolve("a.txt")));
        assertTrue(h.index().state().baselineValid());
        String revertOutput = h.agent.getToolRegistry().executeTool(
                "revert_turn", "{\"offset\":1}");
        assertTrue(revertOutput.contains("成功") || revertOutput.contains("已恢复"),
                revertOutput);
        assertEquals("A\n", Files.readString(project.resolve("a.txt")));
        SessionTreeIndex.TreeState afterRevert = h.index().state();
        assertFalse(afterRevert.baselineValid());
        assertTrue(afterRevert.baselineReason().contains("旧快照恢复")
                        || afterRevert.baselineReason().contains("基准"),
                afterRevert.baselineReason());
        assertEquals(h.lastNode, h.index().selectedRef());
    }

    /** 独立 JVM 只负责持锁，不读写任何测试项目文件。 */
    public static final class RestoreLockHolder {
        public static void main(String[] args) throws Exception {
            try (FileChannel channel = FileChannel.open(Path.of(args[0]),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = channel.lock()) {
                System.out.println("HELD");
                System.out.flush();
                new BufferedReader(new InputStreamReader(System.in)).readLine();
            }
        }
    }
}
