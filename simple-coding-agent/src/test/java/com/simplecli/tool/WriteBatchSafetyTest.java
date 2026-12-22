package com.simplecli.tool;

import com.simplecli.ai.runtime.CancellationContext;
import com.simplecli.ai.runtime.CancellationToken;
import com.simplecli.core.ToolExecutionResult;
import com.simplecli.core.ToolInvocation;
import com.simplecli.hitl.ApprovalRequest;
import com.simplecli.hitl.ApprovalResult;
import com.simplecli.hitl.HitlHandler;
import com.simplecli.hitl.HitlToolRegistry;
import com.simplecli.hitl.SwitchableHitlHandler;
import com.simplecli.hitl.TerminalHitlHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** 本地临时工作区内验证写段的顺序、公平性、审批、失败、取消和回滚互斥。 */
class WriteBatchSafetyTest {
    @TempDir Path root;
    private String previousAuditDir;

    @BeforeEach
    void isolateAudit() {
        previousAuditDir = System.getProperty("simplecli.audit.dir");
        System.setProperty("simplecli.audit.dir", root.resolve("audit").toString());
    }

    @AfterEach
    void cleanup() {
        WriteCoordinator.fileCriticalEntryProbe = null;
        WriteCoordinator.fileCriticalExitProbe = null;
        if (previousAuditDir == null) System.clearProperty("simplecli.audit.dir");
        else System.setProperty("simplecli.audit.dir", previousAuditDir);
    }

    @Test
    void defaultCliAutoModeIsReallyEligibleWithoutDisablingSafety() throws Exception {
        SwitchableHitlHandler handler = new SwitchableHitlHandler(new TerminalHitlHandler(false));
        handler.setHighRiskConfirmationEnabled(true); // auto，交互式 CLI 的真实默认配置
        HitlToolRegistry registry = new HitlToolRegistry(handler);
        registry.setProjectPath(root.toString());
        CountDownLatch arrived = new CountDownLatch(2);
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        WriteCoordinator.fileCriticalEntryProbe = path -> {
            peak.accumulateAndGet(inside.incrementAndGet(), Math::max);
            arrived.countDown();
            try {
                assertTrue(arrived.await(5, TimeUnit.SECONDS), "两处真实临界区应同时进入");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                inside.decrementAndGet();
            }
        };
        List<ToolExecutionResult> results = run(registry, List.of(write("a", "a.txt", "A"),
                write("b", "b.txt", "B")));
        assertEquals(List.of("a", "b"), results.stream().map(ToolExecutionResult::id).toList());
        assertTrue(results.stream().allMatch(ToolExecutionResult::successful), results.toString());
        assertEquals(2, peak.get());
        assertEquals("A", Files.readString(root.resolve("a.txt")));
        assertEquals("B", Files.readString(root.resolve("b.txt")));
    }

    @Test
    void relativeAndMissingTargetsChainEditInOrder() throws Exception {
        ToolRegistry registry = registry();
        List<ToolExecutionResult> results = run(registry, List.of(
                write("first", "sub/../fresh.txt", "A"),
                edit("second", "fresh.txt", "A", "B"),
                edit("third", "fresh.txt", "B", "C")));
        assertTrue(results.stream().allMatch(ToolExecutionResult::successful), results.toString());
        assertEquals(List.of("first", "second", "third"), results.stream().map(ToolExecutionResult::id).toList());
        assertEquals("C", Files.readString(root.resolve("fresh.txt")));
    }

    @Test
    void caseVariantOnCaseInsensitiveFileSystemIsTheSameResource() throws Exception {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("dos"),
                "该系统不提供 Windows 大小写不敏感的 dos 文件视图");
        Files.writeString(root.resolve("Case.txt"), "A");
        ToolRegistry registry = registry();
        List<ToolExecutionResult> results = run(registry, List.of(
                edit("first", "Case.txt", "A", "B"),
                edit("second", "CASE.TXT", "B", "C"),
                write("independent", "other.txt", "O")));
        assertTrue(results.stream().allMatch(ToolExecutionResult::successful), results.toString());
        assertEquals("C", Files.readString(root.resolve("Case.txt")));
    }

    @Test
    void symlinkAliasUsesTheSameResourceAndNeverEscapesWorkspace() throws Exception {
        Files.writeString(root.resolve("actual.txt"), "A");
        try {
            Files.createSymbolicLink(root.resolve("alias.txt"), root.resolve("actual.txt"));
        } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
            assumeTrue(false, "本机不允许创建符号链接: " + unavailable.getMessage());
        }
        ToolRegistry registry = registry();
        List<ToolExecutionResult> results = run(registry, List.of(
                edit("first", "actual.txt", "A", "B"),
                edit("second", "alias.txt", "B", "C"),
                write("independent", "other.txt", "O")));
        assertTrue(results.stream().allMatch(ToolExecutionResult::successful), results.toString());
        assertEquals("C", Files.readString(root.resolve("actual.txt")));
    }

    @Test
    void ancestorAndDescendantAreChainedNotStringPrefixGuess() throws Exception {
        ToolRegistry registry = registry();
        AtomicBoolean parentEntered = new AtomicBoolean();
        AtomicBoolean childEnteredTooEarly = new AtomicBoolean();
        WriteCoordinator.fileCriticalEntryProbe = target -> {
            if (target.equals(root.resolve("node"))) parentEntered.set(true);
            if (target.equals(root.resolve("node/child.txt")) && parentEntered.get())
                childEnteredTooEarly.set(true);
        };
        WriteCoordinator.fileCriticalExitProbe = target -> {
            if (target.equals(root.resolve("node"))) parentEntered.set(false);
        };
        List<ToolExecutionResult> results = run(registry, List.of(
                write("parent", "node", "file-not-dir"),
                write("child", "node/child.txt", "impossible"),
                write("sibling", "node-other.txt", "fine")));
        assertEquals(List.of("parent", "child", "sibling"), results.stream().map(ToolExecutionResult::id).toList());
        assertFalse(childEnteredTooEarly.get(), "祖先与后代不能在写入临界区交错");
        assertEquals("file-not-dir", Files.readString(root.resolve("node")));
        assertFalse(Files.exists(root.resolve("node/child.txt")));
        assertEquals("fine", Files.readString(root.resolve("node-other.txt")));
        assertFalse(results.get(1).successful(), "目标是文件而非目录，子路径失败应是失败状态");
    }

    @Test
    void pausedA1DoesNotStarveIndependentB1AndFailuresDoNotBlockNextEdit() throws Exception {
        ToolRegistry registry = registry();
        CountDownLatch aEntered = new CountDownLatch(1);
        CountDownLatch bEntered = new CountDownLatch(1);
        CountDownLatch releaseA = new CountDownLatch(1);
        WriteCoordinator.fileCriticalEntryProbe = path -> {
            if (path.getFileName().toString().equals("a.txt")) {
                aEntered.countDown();
                try { releaseA.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            } else if (path.getFileName().toString().equals("b.txt")) {
                bEntered.countDown();
            }
        };
        List<ToolInvocation> calls = List.of(
                write("a1", "a.txt", "A"),
                edit("a2", "a.txt", "wrong-old-text", "X"),
                edit("a3", "a.txt", "A", "B"),
                edit("a4", "a.txt", "B", "C"),
                write("b1", "b.txt", "B"));
        ExecutorService runner = Executors.newSingleThreadExecutor();
        try {
            Future<List<ToolExecutionResult>> future = runner.submit(() -> run(registry, calls));
            assertTrue(aEntered.await(5, TimeUnit.SECONDS));
            assertTrue(bEntered.await(5, TimeUnit.SECONDS), "A1 未释放时，独立资源 B1 仍应能启动");
            releaseA.countDown();
            List<ToolExecutionResult> results = future.get(10, TimeUnit.SECONDS);
            assertEquals(List.of("a1", "a2", "a3", "a4", "b1"),
                    results.stream().map(ToolExecutionResult::id).toList());
            assertFalse(results.get(1).successful(), "错误旧文本应失败，而非阻塞后继");
            assertTrue(results.get(2).successful(), results.get(2).result());
            assertEquals("C", Files.readString(root.resolve("a.txt")));
            assertEquals("B", Files.readString(root.resolve("b.txt")));
        } finally {
            releaseA.countDown();
            runner.shutdownNow();
        }
    }

    @Test
    void askModeParameterRevisionAndRejectionStayOnSerialApprovalPath() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HitlHandler handler = new HitlHandler() {
            @Override public boolean isEnabled() { return true; }
            @Override public void setEnabled(boolean enabled) { }
            @Override public ApprovalResult requestApproval(ApprovalRequest request) {
                return requests.getAndIncrement() == 0
                        ? ApprovalResult.modify(write("modified", "a.txt", "modified").argumentsJson())
                        : ApprovalResult.reject("denied by user");
            }
        };
        HitlToolRegistry registry = new HitlToolRegistry(handler);
        registry.setProjectPath(root.toString());
        List<ToolExecutionResult> results = run(registry, List.of(
                write("first", "b.txt", "ignored"), write("second", "c.txt", "not-written"),
                write("third", "d.txt", "never-start")));
        assertEquals(3, requests.get());
        assertEquals("modified", Files.readString(root.resolve("a.txt")));
        assertFalse(Files.exists(root.resolve("b.txt")));
        assertFalse(Files.exists(root.resolve("c.txt")));
        assertFalse(results.get(1).successful());
        assertEquals(List.of("first", "second", "third"), results.stream().map(ToolExecutionResult::id).toList());
    }

    @Test
    void mixedAllowedBlockedAndInvalidCallsKeepResultIdsAndObservation() throws Exception {
        class ObservingRegistry extends ToolRegistry {
            List<ToolExecutionResult> seen;
            @Override public void onPolicyToolResults(List<ToolExecutionResult> results) { seen = List.copyOf(results); }
        }
        ObservingRegistry registry = new ObservingRegistry();
        registry.setProjectPath(root.toString());
        List<ToolInvocation> batch = List.of(
                write("a", "a.txt", "A"),
                new ToolInvocation("unknown-mcp", "mcp__unknown__whatever", "{}"),
                new ToolInvocation("invalid", "write_file", "{\"path\":\"bad.txt\"}"),
                write("b", "b.txt", "B"),
                write("c", "c.txt", "C"));
        List<ToolExecutionResult> results = run(registry, batch);
        assertEquals(batch.stream().map(ToolInvocation::id).toList(),
                results.stream().map(ToolExecutionResult::id).toList());
        assertEquals(results.stream().map(ToolExecutionResult::id).toList(),
                registry.seen.stream().map(ToolExecutionResult::id).toList());
        assertFalse(results.get(1).successful());
        assertFalse(results.get(2).successful());
        assertEquals("A", Files.readString(root.resolve("a.txt")));
        assertEquals("B", Files.readString(root.resolve("b.txt")));
        assertEquals("C", Files.readString(root.resolve("c.txt")));
        assertFalse(Files.exists(root.resolve("bad.txt")));
        // 内置写入三条成功 + 一条参数错误，审计记录恰好四条。
        assertEquals(4, registry.getAuditLog().readRecent(10).size());
    }

    @Test
    void cancellingWhileFirstFileCriticalSectionIsPausedPreventsDependentLateWrites() throws Exception {
        ToolRegistry registry = registry();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<CancellationToken> token = new AtomicReference<>();
        WriteCoordinator.fileCriticalEntryProbe = path -> {
            if (path.getFileName().toString().equals("a.txt")) {
                entered.countDown();
                try { release.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        };
        ExecutorService runner = Executors.newSingleThreadExecutor();
        try {
            Future<List<ToolExecutionResult>> future = runner.submit(() -> {
                CancellationToken runToken = CancellationContext.startRun();
                token.set(runToken);
                try { return run(registry, List.of(write("a", "a.txt", "A"),
                        edit("a2", "a.txt", "A", "B"), write("other", "other.txt", "O"))); }
                finally { CancellationContext.clear(runToken); }
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            token.get().cancel();
            release.countDown();
            List<ToolExecutionResult> results = future.get(10, TimeUnit.SECONDS);
            assertFalse(results.get(0).successful(), "取消后未进入原子替换应报告失败");
            assertFalse(results.get(1).successful());
            assertFalse(Files.exists(root.resolve("a.txt")));
            assertEquals(Files.exists(root.resolve("other.txt")), results.get(2).successful(),
                    "已经实际写完的独立任务应如实报告成功，未落盘则应失败");
            assertEquals("next", run(registry, List.of(write("next", "next.txt", "next")))
                    .get(0).id());
            assertEquals("next", Files.readString(root.resolve("next.txt")));
        } finally {
            release.countDown();
            runner.shutdownNow();
        }
    }

    @Test
    void rollbackWorkspaceLockWaitsForWholeWriteSegmentAndThenRuns() throws Exception {
        ToolRegistry registry = registry();
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        WriteCoordinator.fileCriticalEntryProbe = path -> {
            if (path.getFileName().toString().equals("a.txt")) {
                firstEntered.countDown();
                try { release.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        };
        ExecutorService runner = Executors.newFixedThreadPool(2);
        try {
            Future<List<ToolExecutionResult>> batch = runner.submit(() -> run(registry,
                    List.of(write("a", "a.txt", "A"), write("b", "b.txt", "B"))));
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS));
            CountDownLatch rollbackQueued = new CountDownLatch(1);
            AtomicBoolean rollbackAcquired = new AtomicBoolean();
            Future<?> rollback = runner.submit(() -> {
                rollbackQueued.countDown();
                try {
                    WriteCoordinator.forRoot(root).withWorkspaceLock(() -> {
                        rollbackAcquired.set(true);
                        return null; // 测试仅验证回滚使用的同一独占锁；不执行真实快照恢复
                    });
                } catch (IOException e) { throw new AssertionError(e); }
            });
            assertTrue(rollbackQueued.await(5, TimeUnit.SECONDS));
            assertThrows(java.util.concurrent.TimeoutException.class,
                    () -> rollback.get(150, TimeUnit.MILLISECONDS), "写段未释放时回滚不得拿到独占锁");
            assertFalse(rollbackAcquired.get());
            release.countDown();
            assertTrue(batch.get(10, TimeUnit.SECONDS).stream().allMatch(ToolExecutionResult::successful));
            rollback.get(5, TimeUnit.SECONDS);
            assertTrue(rollbackAcquired.get());
        } finally {
            release.countDown();
            runner.shutdownNow();
        }
    }

    @Test
    void unavailableCrossProcessLockFallsBackToOriginalInJvmSerialPath() throws Exception {
        Files.writeString(root.resolve(".simplecli"), "not a directory");
        ToolRegistry registry = registry();
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        WriteCoordinator.fileCriticalEntryProbe = target -> peak.accumulateAndGet(inside.incrementAndGet(), Math::max);
        WriteCoordinator.fileCriticalExitProbe = target -> inside.decrementAndGet();
        List<ToolExecutionResult> results = run(registry,
                List.of(write("a", "a.txt", "A"), write("b", "b.txt", "B")));
        assertTrue(results.stream().allMatch(ToolExecutionResult::successful), results.toString());
        assertEquals(1, peak.get(), "锁文件不可用时退回 JVM 原有串行保护");
        assertEquals("A", Files.readString(root.resolve("a.txt")));
    }

    @Test
    void waitingDependenciesTimeOutWithoutLateWritesAndNextBatchWorks() throws Exception {
        ToolRegistry registry = new ToolRegistry(1, 1);
        registry.setProjectPath(root.toString());
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        WriteCoordinator.fileCriticalEntryProbe = path -> {
            if (path.getFileName().toString().equals("a.txt")) {
                entered.countDown();
                try { release.await(4, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        };
        ExecutorService runner = Executors.newSingleThreadExecutor();
        try {
            Future<List<ToolExecutionResult>> future = runner.submit(() -> run(registry, List.of(
                    write("a1", "a.txt", "A"), write("a2", "a.txt", "B"),
                    write("b", "b.txt", "B"))));
            assertTrue(entered.await(4, TimeUnit.SECONDS));
            // 用有界等待跨越 1 秒的整段预算；第一处已进入临界区的写入不会被
            // Future.cancel 当作已经退出，协调线程要等它真正退出才能释放批次锁。
            assertFalse(release.await(1300, TimeUnit.MILLISECONDS));
            release.countDown();
            List<ToolExecutionResult> results = future.get(6, TimeUnit.SECONDS);
            assertFalse(results.get(0).successful());
            assertTrue(results.get(1).timedOut(), "等待同资源的第二次写入不能在超时后迟到落盘");
            assertFalse(Files.exists(root.resolve("a.txt")));
            assertTrue(run(registry, List.of(write("next", "next.txt", "ok"))).get(0).successful());
            assertEquals("ok", Files.readString(root.resolve("next.txt")));
        } finally {
            release.countDown();
            runner.shutdownNow();
        }
    }

    @Test
    void coordinatorInterruptionWaitsForWorkersAndDoesNotLeakLocks() throws Exception {
        ToolRegistry registry = registry();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Thread> coordinator = new AtomicReference<>();
        WriteCoordinator.fileCriticalEntryProbe = path -> {
            if (path.getFileName().toString().equals("a.txt")) {
                entered.countDown();
                try { release.await(6, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        };
        ExecutorService runner = Executors.newSingleThreadExecutor();
        try {
            Future<List<ToolExecutionResult>> future = runner.submit(() -> {
                coordinator.set(Thread.currentThread());
                return run(registry, List.of(write("a", "a.txt", "A"),
                        write("b", "b.txt", "B"), write("a2", "a.txt", "second")));
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            coordinator.get().interrupt();
            release.countDown();
            List<ToolExecutionResult> results = future.get(8, TimeUnit.SECONDS);
            assertEquals(List.of("a", "b", "a2"), results.stream().map(ToolExecutionResult::id).toList());
            assertFalse(Files.exists(root.resolve("a2.txt")));
            assertTrue(run(registry(), List.of(write("new", "new.txt", "safe"))).get(0).successful());
            assertEquals("safe", Files.readString(root.resolve("new.txt")));
        } finally {
            release.countDown();
            runner.shutdownNow();
        }
    }

    @Test
    void boundedQueueRejectsOverflowExplicitlyWithoutLosingOtherResults() throws Exception {
        ToolRegistry registry = registry();
        CountDownLatch fourStarted = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        WriteCoordinator.fileCriticalEntryProbe = path -> {
            fourStarted.countDown();
            try { release.await(8, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        };
        List<ToolInvocation> calls = new ArrayList<>();
        for (int i = 0; i < 270; i++) calls.add(write("w" + i, "file" + i + ".txt", "v" + i));
        ExecutorService runner = Executors.newSingleThreadExecutor();
        try {
            Future<List<ToolExecutionResult>> future = runner.submit(() -> run(registry, calls));
            assertTrue(fourStarted.await(5, TimeUnit.SECONDS));
            assertThrows(java.util.concurrent.TimeoutException.class,
                    () -> future.get(200, TimeUnit.MILLISECONDS));
            release.countDown();
            List<ToolExecutionResult> results = future.get(12, TimeUnit.SECONDS);
            assertEquals(270, results.size());
            assertEquals(calls.stream().map(ToolInvocation::id).toList(),
                    results.stream().map(ToolExecutionResult::id).toList());
            assertTrue(results.stream().anyMatch(r -> r.result().contains("队列已满")),
                    "超过 4 个工作线程加 256 个排队名额，应明确报告拒绝");
            assertTrue(results.stream().filter(ToolExecutionResult::successful).count() > 200,
                    "被接受的任务仍应完成并保留原索引");
        } finally {
            release.countDown();
            runner.shutdownNow();
        }
    }

    @Test
    void callbackFailureDoesNotReplayCompletedWrites() throws Exception {
        ToolRegistry registry = registry();
        AtomicInteger callbacks = new AtomicInteger();
        registry.setWriteFileObserver((path, content) -> {
            callbacks.incrementAndGet();
            throw new IllegalStateException("display unavailable");
        });
        List<ToolExecutionResult> results = run(registry, List.of(
                write("a", "a.txt", "A"), write("b", "b.txt", "B")));
        assertTrue(results.stream().allMatch(ToolExecutionResult::successful), results.toString());
        assertEquals(2, callbacks.get(), "回调失败不能重试已经完成的磁盘写入");
        assertEquals("A", Files.readString(root.resolve("a.txt")));
        assertEquals("B", Files.readString(root.resolve("b.txt")));
    }

    @Test
    void browserInBatchForcesAllWritesBackToOriginalSerialExecution() throws Exception {
        ToolRegistry registry = registry();
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        WriteCoordinator.fileCriticalEntryProbe = path ->
                peak.accumulateAndGet(inside.incrementAndGet(), Math::max);
        WriteCoordinator.fileCriticalExitProbe = path -> inside.decrementAndGet();
        List<ToolExecutionResult> results = registry.executeTools(List.of(
                write("first", "first.txt", "one"),
                new ToolInvocation("browser", "browser_status", "{}"),
                write("second", "second.txt", "two")));
        assertEquals(List.of("first", "browser", "second"),
                results.stream().map(ToolExecutionResult::id).toList());
        assertEquals(1, peak.get(), "含浏览器工具的整个批次仍强制串行");
        assertEquals("two", Files.readString(root.resolve("second.txt")));
    }

    @Test
    void wechatChannelStillChecksPolicyAndCanWriteOnlyAllowedFiles() throws Exception {
        var decider = new com.simplecli.wechat.WechatPolicyDecider(
                com.simplecli.wechat.WechatPolicyConfig.forWorkspace(root));
        var registry = new com.simplecli.wechat.WechatToolRegistry(decider);
        registry.setProjectPath(root.toString());
        List<ToolExecutionResult> results = registry.executeTools(List.of(
                write("a", "a.txt", "A"), write("b", "b.txt", "B"),
                new ToolInvocation("revert", "revert_turn", "{}")));
        assertEquals(List.of("a", "b", "revert"), results.stream().map(ToolExecutionResult::id).toList());
        assertTrue(results.get(0).successful());
        assertTrue(results.get(1).successful());
        assertFalse(results.get(2).successful(), "微信默认禁止远程回滚");
        assertTrue(results.get(2).result().contains("微信通道策略拒绝"));
        assertEquals("A", Files.readString(root.resolve("a.txt")));
    }

    @Test
    void approvalModeChangingAfterSchedulingFailsClosedWithoutWaitingInsideLock() throws Exception {
        AtomicBoolean askMode = new AtomicBoolean(false);
        AtomicInteger requests = new AtomicInteger();
        HitlHandler handler = new HitlHandler() {
            @Override public boolean isEnabled() { return askMode.get(); }
            @Override public void setEnabled(boolean enabled) { askMode.set(enabled); }
            @Override public ApprovalResult requestApproval(ApprovalRequest request) {
                requests.incrementAndGet();
                return ApprovalResult.reject("must not prompt while batch lock held");
            }
        };
        HitlToolRegistry registry = new HitlToolRegistry(handler);
        registry.setProjectPath(root.toString());
        registry.setWriteFileObserver((path, data) -> {
            if (path.equals("a.txt")) askMode.set(true);
        });
        List<ToolExecutionResult> results = run(registry, List.of(
                write("a1", "a.txt", "A"), write("b1", "b.txt", "B"),
                write("a2", "a.txt", "second")));
        assertTrue(results.get(0).successful(), results.get(0).result());
        assertFalse(results.get(2).successful(), "切换成 ask 后，依赖中的后续写必须 fail closed");
        assertTrue(results.get(2).result().contains("审批模式已变更"), results.get(2).result());
        assertEquals(0, requests.get(), "批次外锁尚被持有时不能弹人工确认");
        assertEquals("A", Files.readString(root.resolve("a.txt")));
    }

    @Test
    void callbacksCaptureEachSameFileRevisionAndCannotReenterWriteLock() throws Exception {
        ToolRegistry registry = registry();
        List<String> revisions = new java.util.concurrent.CopyOnWriteArrayList<>();
        registry.setWriteFileObserver((path, data) -> {
            if (path.equals("a.txt")) {
                revisions.add(data[0] + "->" + data[1]);
                ToolExecutionResult nested = registry.executeTools(List.of(write("nested", "nested.txt", "N"))).get(0);
                assertFalse(nested.successful(), "回调不能借用批次凭证提交新的写入");
            }
        });
        List<ToolExecutionResult> results = run(registry, List.of(
                write("a1", "a.txt", "A"), write("b", "b.txt", "B"),
                write("a2", "a.txt", "C")));
        assertTrue(results.stream().allMatch(ToolExecutionResult::successful), results.toString());
        assertEquals(List.of("null->A", "A->C"), revisions);
        assertFalse(Files.exists(root.resolve("nested.txt")));
    }

    @Test
    void workspaceChangeBeforeAtomicReplaceInvalidatesBatchPermit() throws Exception {
        ToolRegistry registry = registry();
        Path otherRoot = Files.createDirectory(root.resolve("other-workspace"));
        AtomicBoolean changed = new AtomicBoolean();
        WriteCoordinator.fileCriticalEntryProbe = path -> {
            if (changed.compareAndSet(false, true)) registry.setProjectPath(otherRoot.toString());
        };
        List<ToolExecutionResult> results = run(registry, List.of(
                write("a", "a.txt", "A"), write("b", "b.txt", "B")));
        assertFalse(results.get(0).successful());
        assertFalse(results.get(1).successful());
        assertFalse(Files.exists(root.resolve("a.txt")));
        assertFalse(Files.exists(root.resolve("b.txt")));
        assertFalse(Files.exists(otherRoot.resolve("a.txt")));
    }

    @Test
    void readsAndCommandAreBarriersAroundParallelWriteSegment() throws Exception {
        Files.writeString(root.resolve("a.txt"), "old");
        ToolRegistry registry = registry();
        List<ToolExecutionResult> results = registry.executeTools(List.of(
                new ToolInvocation("read-before", "read_file", "{\"path\":\"a.txt\"}"),
                write("a", "a.txt", "new"), write("b", "b.txt", "B"),
                new ToolInvocation("command", "execute_command", "{\"command\":\"echo local-barrier\"}"),
                new ToolInvocation("read-after", "read_file", "{\"path\":\"a.txt\"}")));
        assertEquals(List.of("read-before", "a", "b", "command", "read-after"),
                results.stream().map(ToolExecutionResult::id).toList());
        assertTrue(results.get(0).result().contains("old"));
        assertTrue(results.get(3).result().contains("local-barrier"), results.get(3).result());
        assertTrue(results.get(4).result().contains("new"));
        assertEquals("new", Files.readString(root.resolve("a.txt")));
    }

    private ToolRegistry registry() {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(root.toString());
        return registry;
    }

    private static ToolInvocation write(String id, String path, String content) {
        return WriteBatchConcurrencyTest.invocation(id, "write_file", path, content);
    }

    private static ToolInvocation edit(String id, String path, String oldText, String newText) {
        return new ToolInvocation(id, "edit_file", "{\"path\":\"" + path
                + "\",\"old_text\":\"" + oldText + "\",\"new_text\":\"" + newText + "\"}");
    }

    private static List<ToolExecutionResult> run(ToolRegistry registry, List<ToolInvocation> invocations) {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("在临时工作区中读写本地文件");
        return policy.execute(registry, invocations, policy.expose(registry.getToolDefinitions()));
    }
}
