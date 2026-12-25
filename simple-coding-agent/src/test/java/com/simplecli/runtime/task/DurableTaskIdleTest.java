package com.simplecli.runtime.task;

import com.simplecli.agent.ExecutionOutcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/** 任务 A 验收：空闲等待、条件唤醒与数据库异常退避（A01–A08）。 */
class DurableTaskIdleTest {
    private static final long IDLE_WARMUP_MS = 1_000L;
    private static final long IDLE_WINDOW_MS = 5_000L;

    @TempDir
    Path tempDir;

    @Test
    void a01SingleIdleWorkerDoesNotBusyPoll() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("a01-project"));
        try (DurableTaskManager manager = new DurableTaskManager(
                tempDir.resolve("a01.db"),
                prompt -> ExecutionOutcome.completed("done:" + prompt), 1)) {
            manager.setWorkspaceRoot(project);
            manager.start();
            Thread.sleep(IDLE_WARMUP_MS);
            long attemptsBefore = manager.claimAttemptCount();
            long emptyBefore = manager.emptyClaimCount();
            long checksBefore = manager.workspaceAdmissionCheckCount();

            Thread.sleep(IDLE_WINDOW_MS);

            long attempts = manager.claimAttemptCount() - attemptsBefore;
            long empty = manager.emptyClaimCount() - emptyBefore;
            long checks = manager.workspaceAdmissionCheckCount() - checksBefore;
            assertTrue(empty <= 25,
                    "单 Worker 5 秒空闲最多 25 次空领取，实际 " + empty + "，总领取 " + attempts);
            assertTrue(attempts <= 25,
                    "单 Worker 5 秒空闲最多 25 次领取查询，实际 " + attempts);
            assertTrue(checks <= 25,
                    "单 Worker 5 秒空闲最多 25 次准入/目录检查，实际 " + checks);
            assertTrue(attempts >= 1, "空闲时仍应按等待超时周期复查");
            assertTrue(manager.permitGrantCount() == manager.permitCloseCount(),
                    "空领取后许可必须全部归还");
        }
    }

    @Test
    void a02FourIdleWorkersDoNotWakeEachOtherAndStayWithinBudget() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("a02-project"));
        try (DurableTaskManager manager = new DurableTaskManager(
                tempDir.resolve("a02.db"),
                prompt -> ExecutionOutcome.completed("done:" + prompt), 4)) {
            manager.setWorkspaceRoot(project);
            manager.start();
            Thread.sleep(IDLE_WARMUP_MS);
            long attemptsBefore = manager.claimAttemptCount();
            long emptyBefore = manager.emptyClaimCount();
            long checksBefore = manager.workspaceAdmissionCheckCount();
            long grantsBefore = manager.permitGrantCount();

            Thread.sleep(IDLE_WINDOW_MS);

            long attempts = manager.claimAttemptCount() - attemptsBefore;
            long empty = manager.emptyClaimCount() - emptyBefore;
            long checks = manager.workspaceAdmissionCheckCount() - checksBefore;
            long grants = manager.permitGrantCount() - grantsBefore;
            assertTrue(empty <= 100,
                    "4 个 Worker 5 秒空闲合计最多 100 次空领取，实际 " + empty + "，总领取 " + attempts);
            assertTrue(attempts <= 100, "4 个 Worker 5 秒空闲合计最多 100 次查询，实际 " + attempts);
            assertTrue(checks <= 100, "4 个 Worker 5 秒空闲最多 100 次目录检查，实际 " + checks);
            assertTrue(grants >= 1, "仍应周期复查");
            assertTrue(manager.permitGrantCount() == manager.permitCloseCount(),
                    "空领取后许可必须全部归还");
        }
    }

    @Test
    void a03EnqueueBetweenEmptyClaimAndWaitIsNotLost() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        CountDownLatch executed = new CountDownLatch(1);
        CountDownLatch hookEntered = new CountDownLatch(1);
        CountDownLatch hookRelease = new CountDownLatch(1);
        try (DurableTaskManager manager = new DurableTaskManager(
                tempDir.resolve("a03.db"), prompt -> {
                    executions.incrementAndGet();
                    executed.countDown();
                    return ExecutionOutcome.completed("done:" + prompt);
                }, 1)) {
            // 注入远长于默认值的等待窗口：若跳过版本检查就会卡 10 秒而不是快速执行。
            manager.setIdleWaitMillis(10_000L);
            manager.testAfterEmptyClaimBeforeWaitHook = () -> {
                hookEntered.countDown();
                try {
                    assertTrue(hookRelease.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            };
            manager.start();
            assertTrue(hookEntered.await(5, TimeUnit.SECONDS), "Worker 应完成一次空查询并停在等待前");
            long skipsBefore = manager.idleWaitSkipCount();

            DurableTask task = manager.enqueue("between-query-and-wait");
            manager.testAfterEmptyClaimBeforeWaitHook = null;
            long releasedAt = System.nanoTime();
            hookRelease.countDown();

            assertTrue(executed.await(2, TimeUnit.SECONDS),
                    "版本已变化应跳过等待直接重新判断，不应睡满 10 秒");
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - releasedAt);
            DurableTask done = awaitTerminal(manager, task.id(), 2000);
            assertEquals(TaskStatus.COMPLETED, done.status());
            assertEquals("done:between-query-and-wait", done.result());
            assertEquals(1, executions.get(), "任务只能执行一次");
            assertTrue(manager.idleWaitSkipCount() > skipsBefore,
                    "本次空领取应因通知版本变化跳过等待");
            assertTrue(elapsedMs < 2000, "实际耗时 " + elapsedMs + "ms");
        }
    }

    @Test
    void a04WaitingWakeAndBacklogDoNotSleepPerTask() throws Exception {
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger executions = new AtomicInteger();
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        try (DurableTaskManager manager = new DurableTaskManager(
                tempDir.resolve("a04.db"), prompt -> {
                    order.add(prompt);
                    executions.incrementAndGet();
                    if (prompt.equals("backlog-0")) {
                        firstStarted.countDown();
                        try {
                            assertTrue(releaseFirst.await(5, TimeUnit.SECONDS));
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            return new ExecutionOutcome(ExecutionOutcome.Reason.CANCELLED, "interrupted");
                        }
                    }
                    return ExecutionOutcome.completed("done:" + prompt);
                }, 1)) {
            manager.setIdleWaitMillis(10_000L);
            manager.start();
            waitUntil(() -> manager.idleWaitBlockCount() >= 1, 2000,
                    "单 Worker 应进入空闲等待");

            // 已进入空闲等待后本地入队：应立即被条件唤醒，而不是等 10 秒。
            long t0 = System.nanoTime();
            DurableTask quick = manager.enqueue("wake-while-idle");
            DurableTask quickDone = awaitTerminal(manager, quick.id(), 2000);
            long wakeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertEquals(TaskStatus.COMPLETED, quickDone.status());
            assertTrue(wakeMs < 2000, "等待中的 Worker 应在 2 秒内被唤醒，实际 " + wakeMs + "ms");

            // 连续入队积压：第一条占着 Worker 时把其余任务排入队列，随后一次放行。
            DurableTask first = manager.enqueue("backlog-0");
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS));
            List<String> backlogIds = new ArrayList<>();
            for (int i = 1; i <= 6; i++) {
                backlogIds.add(manager.enqueue("backlog-" + i).id());
            }
            long releaseAt = System.nanoTime();
            releaseFirst.countDown();
            DurableTask firstDone = awaitTerminal(manager, first.id(), 3000);
            assertEquals(TaskStatus.COMPLETED, firstDone.status());
            for (String id : backlogIds) {
                DurableTask done = awaitTerminal(manager, id, 3000);
                assertEquals(TaskStatus.COMPLETED, done.status(), "积压任务应完整执行: " + done);
                assertTrue(done.result().startsWith("done:backlog-"), done.result());
            }
            long backlogMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - releaseAt);
            assertEquals(8, executions.get(), "共 1 条唤醒任务 + 1 条占位任务 + 6 条积压任务");
            assertTrue(backlogMs < 3000,
                    "有积压时不应逐条等待 10 秒空闲窗口，实际 " + backlogMs + "ms");
            assertEquals(8, order.size());
        }
    }

    @Test
    void a05SecondInstanceEnqueueIsDiscoveredWithinBoundedTimeout() throws Exception {
        Path db = tempDir.resolve("a05.db");
        CountDownLatch started = new CountDownLatch(1);
        AtomicInteger executions = new AtomicInteger();
        try (DurableTaskManager first = new DurableTaskManager(db, prompt -> {
            executions.incrementAndGet();
            started.countDown();
            return ExecutionOutcome.completed("first-instance:" + prompt);
        }, 1)) {
            first.start();
            waitUntil(() -> first.idleWaitBlockCount() >= 1, 2000, "首个管理器应进入空闲等待");

            // 另一个管理器实例独立连接同一个 SQLite 文件；不启动它的 Worker，不经过首个实例的本地通知。
            try (DurableTaskManager second = new DurableTaskManager(
                    db, prompt -> ExecutionOutcome.completed("unused"), 1)) {
                long t0 = System.nanoTime();
                DurableTask task = second.enqueue("from-second-instance");
                assertTrue(started.await(5, TimeUnit.SECONDS),
                        "首个管理器应在有界超时内发现另一个实例写入的任务");
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
                DurableTask done = awaitTerminal(first, task.id(), 2000);
                assertEquals(TaskStatus.COMPLETED, done.status());
                assertEquals("first-instance:from-second-instance", done.result());
                assertEquals(1, executions.get(), "同一任务只能执行一次");
                assertTrue(elapsedMs < 4000, "发现耗时应有界，实际 " + elapsedMs + "ms");
            }
        }
    }

    @Test
    void a06BlockedAdmissionDoesNotClaimAndReopenRunsOnce() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("a06-project"));
        Path db = tempDir.resolve("a06.db");
        CountDownLatch executed = new CountDownLatch(1);
        AtomicInteger executions = new AtomicInteger();
        try (DurableTaskManager manager = new DurableTaskManager(db, prompt -> {
            executions.incrementAndGet();
            executed.countDown();
            return ExecutionOutcome.completed("done:" + prompt);
        }, 1)) {
            manager.setWorkspaceRoot(project);
            manager.start();
            waitUntil(() -> manager.idleWaitBlockCount() >= 1, 2000, "空闲 Worker 应进入等待");
            assertTrue(manager.permitGrantCount() == manager.permitCloseCount(),
                    "空闲期不得持有运行许可或工作区票据");

            manager.blockAdmission("工作区恢复进行中");
            Thread.sleep(400); // 让空闲等待按周期复查到阻塞状态
            long claimsWhenBlocked = manager.claimAttemptCount();
            long permWhenBlocked = manager.permitGrantCount();
            Thread.sleep(500);
            assertEquals(claimsWhenBlocked, manager.claimAttemptCount(),
                    "阻塞期间不得领取任务");
            assertEquals(permWhenBlocked, manager.permitGrantCount(),
                    "阻塞期间不得发放新的运行许可");
            assertEquals(0, executions.get());

            try (DurableTaskManager second = new DurableTaskManager(
                    db, prompt -> ExecutionOutcome.completed("unused"), 1)) {
                DurableTask task = second.enqueue("queued-while-blocked");
                Thread.sleep(300);
                assertEquals(0, executions.get(), "阻塞期间已入队任务也不得执行");
                manager.openAdmission();
                assertTrue(executed.await(3, TimeUnit.SECONDS), "重新开放后应被唤醒并执行");
                DurableTask done = awaitTerminal(manager, task.id(), 2000);
                assertEquals(TaskStatus.COMPLETED, done.status());
                assertEquals("done:queued-while-blocked", done.result());
                assertEquals(1, executions.get(), "重新开放后不得重复执行");
            }
            awaitPermitsReturned(manager, 2000);
        }
    }

    @Test
    void a07ClaimFailureBackoffRateLimitedLoggingAndRecovery() throws Exception {
        Path db = tempDir.resolve("a07.db");
        String secretPrompt = "secret-prompt-body-must-not-be-logged";
        AtomicInteger failures = new AtomicInteger();
        List<Long> failureTimes = new CopyOnWriteArrayList<>();
        AtomicInteger executions = new AtomicInteger();
        DurableTaskManager manager = new DurableTaskManager(db, prompt -> {
            executions.incrementAndGet();
            return ExecutionOutcome.completed("recovered:" + prompt);
        }, 1);
        try {
            manager.testClaimFailureInjector = () -> {
                failures.incrementAndGet();
                failureTimes.add(System.nanoTime());
                throw new SQLException("simulated claim failure");
            };
            DurableTask task = manager.enqueue(secretPrompt);

            PrintStream originalErr = System.err;
            ByteArrayOutputStream captured = new ByteArrayOutputStream();
            System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
            try {
                manager.start();
                waitUntil(() -> failures.get() >= 3, 3000,
                        "数据库领取异常应持续重试并累计至少 3 次");
            } finally {
                System.setErr(originalErr);
            }

            List<Long> times = new ArrayList<>(failureTimes);
            assertTrue(times.size() >= 3, "应记录至少 3 次失败时间");
            long gap1Ms = TimeUnit.NANOSECONDS.toMillis(times.get(1) - times.get(0));
            long gap2Ms = TimeUnit.NANOSECONDS.toMillis(times.get(2) - times.get(1));
            assertTrue(gap1Ms >= 70, "首次退避应为约 100ms，实际间隔 " + gap1Ms + "ms");
            assertTrue(gap2Ms >= 150, "第二次退避应增至约 200ms，实际间隔 " + gap2Ms + "ms");
            assertTrue(gap2Ms < 3000, "退避应保持有界，实际间隔 " + gap2Ms + "ms");
            assertTrue(manager.claimFailureCount() >= 3);
            assertEquals(1L, manager.claimFailureLogCount(),
                    "同一限频窗口内连续异常只记录一次");
            String logged = captured.toString(StandardCharsets.UTF_8);
            assertTrue(logged.contains("领取任务异常（SQLException）"), "日志应记录异常类别: " + logged);
            assertFalse(logged.contains(secretPrompt), "日志不得包含任务正文");
            assertEquals(0, executions.get(), "数据库故障期间不得执行任务");

            // 故障恢复：成功查询后复位退避，任务不丢失且只执行一次。
            manager.testClaimFailureInjector = null;
            DurableTask done = awaitTerminal(manager, task.id(), 4000);
            assertEquals(TaskStatus.COMPLETED, done.status());
            assertEquals("recovered:" + secretPrompt, done.result());
            assertEquals(1, executions.get(), "任务只能执行一次，不得因回写异常重跑");
            awaitPermitsReturned(manager, 2000);
        } finally {
            manager.close();
        }
    }

    @Test
    void a07CloseInterruptsIdleWaitAndClaimFailureBackoffWait() throws Exception {
        // 空闲等待中 close：应立刻唤醒退出，不等待 10 秒。
        DurableTaskManager idle = new DurableTaskManager(
                tempDir.resolve("a07-close-idle.db"),
                prompt -> ExecutionOutcome.completed("never"), 1);
        try {
            idle.setIdleWaitMillis(10_000L);
            idle.start();
            waitUntil(() -> idle.idleWaitBlockCount() >= 1, 2000, "Worker 应进入空闲等待");
            long t0 = System.nanoTime();
            idle.close();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertTrue(elapsedMs < 1000, "close 应打断空闲等待，实际 " + elapsedMs + "ms");
            assertTrue(idle.permitGrantCount() == idle.permitCloseCount());
        } finally {
            idle.close();
        }
        waitUntil(() -> liveWorkerThreads() == 0, 2000, "关闭后工作线程应退出");

        // 领取异常退避中 close：同样应立刻唤醒退出。
        DurableTaskManager backoff = new DurableTaskManager(
                tempDir.resolve("a07-close-backoff.db"),
                prompt -> ExecutionOutcome.completed("never"), 1);
        try {
            backoff.testClaimFailureInjector = () -> {
                throw new SQLException("persistent claim failure");
            };
            backoff.start();
            waitUntil(() -> backoff.claimFailureCount() >= 1, 2000, "应触发领取异常退避");
            Thread.sleep(20);
            long t0 = System.nanoTime();
            backoff.close();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertTrue(elapsedMs < 1000, "close 应打断退避等待，实际 " + elapsedMs + "ms");
            assertTrue(backoff.permitGrantCount() == backoff.permitCloseCount());
        } finally {
            backoff.close();
        }
        waitUntil(() -> liveWorkerThreads() == 0, 2000, "关闭后工作线程应退出");
    }

    @Test
    void a08ExpiredLeaseIsRecoveredOnceAndCloseLeavesNoTicket() throws Exception {
        Path db = tempDir.resolve("a08.db");
        String taskId;
        try (DurableTaskManager creator = new DurableTaskManager(
                db, prompt -> ExecutionOutcome.completed("never"), 1)) {
            taskId = creator.enqueue("expired-lease").id();
        }
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
             PreparedStatement ps = connection.prepareStatement("""
                     UPDATE runtime_tasks
                     SET status = 'running', owner = 'other-instance', lease_until = ?,
                         execution = 1, cleanup_state = 'running'
                     WHERE id = ?
                     """)) {
            ps.setString(1, Instant.now().minusSeconds(120).toString());
            ps.setString(2, taskId);
            assertEquals(1, ps.executeUpdate());
        }

        CountDownLatch started = new CountDownLatch(1);
        AtomicInteger executions = new AtomicInteger();
        DurableTaskManager manager = new DurableTaskManager(db, prompt -> {
            executions.incrementAndGet();
            started.countDown();
            return ExecutionOutcome.completed("recovered-once:" + prompt);
        }, 1);
        try {
            manager.start();
            assertTrue(started.await(5, TimeUnit.SECONDS), "租约过期任务应被新管理器恢复执行");
            DurableTask done = awaitTerminal(manager, taskId, 3000);
            assertEquals(TaskStatus.COMPLETED, done.status());
            assertEquals("recovered-once:expired-lease", done.result());
            assertEquals(1, executions.get(), "过期任务只能恢复执行一次");
            assertEquals(TaskStatus.COMPLETED, manager.find(taskId).orElseThrow().status());

            manager.blockAdmission("暂停后取消，验证不重复执行");
            try (DurableTaskManager second = new DurableTaskManager(
                    db, prompt -> ExecutionOutcome.completed("unused"), 1)) {
                DurableTask queued = second.enqueue("cancel-me");
                assertTrue(manager.cancel(queued.id()), "阻塞期间取消应正常");
                assertEquals(TaskStatus.CANCELED, manager.find(queued.id()).orElseThrow().status());
            }
            assertFalse(manager.cancel(taskId), "终态任务不可再次取消");
            awaitPermitsReturned(manager, 2000);
        } finally {
            manager.close();
        }
        waitUntil(() -> liveWorkerThreads() == 0, 2000, "关闭后工作线程应退出");
    }

    private static DurableTask awaitTerminal(DurableTaskManager manager, String id, long timeoutMs)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        DurableTask latest = null;
        while (System.nanoTime() < deadline) {
            latest = manager.find(id).orElse(null);
            if (latest != null && latest.terminal()) {
                return latest;
            }
            Thread.sleep(10);
        }
        fail("任务未在 " + timeoutMs + "ms 内结束: " + latest);
        return null;
    }

    private static void waitUntil(BooleanSupplier condition, long timeoutMs, String message)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10);
        }
        fail(message);
    }

    private static void awaitPermitsReturned(DurableTaskManager manager, long timeoutMs)
            throws InterruptedException {
        waitUntil(() -> manager.permitGrantCount() == manager.permitCloseCount(), timeoutMs,
                "运行许可应全部归还: grants=" + manager.permitGrantCount()
                        + " closes=" + manager.permitCloseCount());
    }

    private static int liveWorkerThreads() {
        int count = 0;
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.isAlive() && thread.getName().startsWith("simplecli-task-worker")) {
                count++;
            }
        }
        return count;
    }
}
