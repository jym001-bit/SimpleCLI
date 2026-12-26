package com.simplecli.runtime.task;

import com.simplecli.agent.ExecutionOutcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Worker 分阶段异常处理与失败计数验收（F01–F13）。
 *
 * <p>统计口径：</p>
 * <ul>
 *   <li>consecutiveClaimFailures：单个 Worker 循环的局部连续领取失败次数，claimNext 正常返回（含空领取）即清零；</li>
 *   <li>各阶段管理器累计数：AtomicLong 汇总所有线程的异常，每次异常只加一次，成功不清零；</li>
 *   <li>claimFailureLogs：只统计实际输出的领取异常日志条数；其他阶段按阶段分别限频计数。</li>
 * </ul>
 */
class DurableTaskWorkerFailureTest {

    @TempDir
    Path tempDir;

    // F01：同一 Worker 失败两次、成功空领取、再次失败：连续 1,2,1；累计 1,2,3；新一段从 100ms 退避。
    @Test
    void f01ConsecutiveAndCumulativeClaimCountersAreIndependent() throws Exception {
        Path db = tempDir.resolve("f01.db");
        AtomicInteger attempts = new AtomicInteger();
        List<DurableTaskManager.FailureEvent> events = new CopyOnWriteArrayList<>();
        DurableTaskManager manager = new DurableTaskManager(db,
                prompt -> ExecutionOutcome.completed("ok"), 1);
        try {
            // 精确序列：失败、失败、成功空领取、失败，随后保持成功，避免观察线程切换造成额外失败。
            manager.testClaimFailureInjector = () -> {
                int attempt = attempts.incrementAndGet();
                if (attempt == 1 || attempt == 2 || attempt == 4) {
                    throw new SQLException("claim fail " + attempt);
                }
            };
            manager.testFailureObserver = events::add;
            manager.start();
            waitUntil(() -> events.stream().filter(e -> e.stage() == DurableTaskManager.FailureStage.CLAIM).count() >= 3,
                    4000, "应按失败、失败、成功、失败的序列完成");
            waitUntil(() -> manager.emptyClaimCount() >= 1, 3000, "成功空领取应复位连续计数");

            List<DurableTaskManager.FailureEvent> claimEvents = events.stream()
                    .filter(e -> e.stage() == DurableTaskManager.FailureStage.CLAIM).toList();
            assertEquals(3, claimEvents.size());
            assertEquals(1, claimEvents.get(0).consecutive());
            assertEquals(2, claimEvents.get(1).consecutive());
            assertEquals(1, claimEvents.get(2).consecutive(), "成功空领取后连续计数应从 1 重新开始");
            assertEquals(1, claimEvents.get(0).total());
            assertEquals(2, claimEvents.get(1).total());
            assertEquals(3, claimEvents.get(2).total(), "管理器累计数成功后不清零");
            assertEquals(100, claimEvents.get(0).delayMillis());
            assertEquals(200, claimEvents.get(1).delayMillis());
            assertEquals(100, claimEvents.get(2).delayMillis(), "新一段失败应从 100ms 退避重新开始");
            assertEquals(3, manager.claimFailureCount());
        } finally {
            manager.close();
        }
    }

    // F02：失败后成功领取执行任务再失败：连续从 1 重新开始，累计保留，任务只执行一次。
    @Test
    void f02SuccessfulTaskResetsConsecutiveButKeepsCumulative() throws Exception {
        Path db = tempDir.resolve("f02.db");
        AtomicInteger claimAttempts = new AtomicInteger();
        AtomicInteger executions = new AtomicInteger();
        List<DurableTaskManager.FailureEvent> events = new CopyOnWriteArrayList<>();
        DurableTaskManager manager = new DurableTaskManager(db, prompt -> {
            executions.incrementAndGet();
            return ExecutionOutcome.completed("done:" + prompt);
        }, 1);
        try {
            // 精确序列：第 1 次失败，第 2 次成功领取并执行，第 3 次成功空领取，第 4 次再失败。
            manager.testClaimFailureInjector = () -> {
                int attempt = claimAttempts.incrementAndGet();
                if (attempt == 1 || attempt == 4) {
                    throw new SQLException("claim fail " + attempt);
                }
            };
            manager.testFailureObserver = events::add;
            DurableTask task = manager.enqueue("recover-me");
            manager.start();
            DurableTask done = awaitTerminal(manager, task.id(), 5000);
            assertEquals(TaskStatus.COMPLETED, done.status());
            assertEquals(1, executions.get());
            waitUntil(() -> events.stream().filter(e -> e.stage() == DurableTaskManager.FailureStage.CLAIM).count() >= 2,
                    4000, "任务成功后应再次失败一次");
            waitUntil(() -> manager.emptyClaimCount() >= 1, 3000, "任务完成后应有成功空领取");

            List<DurableTaskManager.FailureEvent> claimEvents = events.stream()
                    .filter(e -> e.stage() == DurableTaskManager.FailureStage.CLAIM).toList();
            assertEquals(2, claimEvents.size());
            assertEquals(1, claimEvents.get(1).consecutive(), "成功执行任务后连续计数从 1 重新开始");
            assertEquals(2, claimEvents.get(1).total(), "累计领取失败数保留");
            assertEquals(1, executions.get(), "任务只能执行一次，不得因计数修复重跑");
        } finally {
            manager.close();
        }
    }

    // F03：两个 Worker 受控交错失败：连续计数互不污染，累计等于实际异常数。
    @Test
    void f03TwoWorkersCountersDoNotCrossPollute() throws Exception {
        Path db = tempDir.resolve("f03.db");
        // worker1 先失败两次，worker2 保持成功空领取；然后 worker2 失败一次。
        List<DurableTaskManager.FailureEvent> events = new CopyOnWriteArrayList<>();
        DurableTaskManager manager = new DurableTaskManager(db,
                prompt -> ExecutionOutcome.completed("ok"), 2);
        try {
            manager.testFailureObserver = events::add;
            manager.testClaimFailureInjector = () -> {
                String worker = Thread.currentThread().getName();
                if (worker.endsWith("-1")) {
                    throw new SQLException("worker1 claim fail");
                }
            };
            manager.start();
            waitUntil(() -> events.stream().filter(e -> e.workerId() == 1).count() >= 2,
                    5000, "worker1 应失败两次");
            List<DurableTaskManager.FailureEvent> w1 = events.stream()
                    .filter(e -> e.workerId() == 1 && e.stage() == DurableTaskManager.FailureStage.CLAIM).toList();
            assertEquals(1, w1.get(0).consecutive());
            assertEquals(2, w1.get(1).consecutive());
            assertEquals(2, w1.get(1).total(), "worker2 的成功空领取不清零累计");
            // 再让 worker2 失败一次（worker1 继续失败也无妨，只看 worker2 的连续数）。
            manager.testClaimFailureInjector = () -> {
                String worker = Thread.currentThread().getName();
                if (worker.endsWith("-1") || worker.endsWith("-2")) {
                    throw new SQLException("both claim fail");
                }
            };
            waitUntil(() -> events.stream().anyMatch(e -> e.workerId() == 2
                    && e.stage() == DurableTaskManager.FailureStage.CLAIM), 5000, "worker2 应失败一次");
            List<DurableTaskManager.FailureEvent> w2 = events.stream()
                    .filter(e -> e.workerId() == 2 && e.stage() == DurableTaskManager.FailureStage.CLAIM).toList();
            assertEquals(1, w2.get(0).consecutive(), "worker2 的连续计数不被 worker1 污染");
            assertTrue(manager.claimFailureCount() >= 3, "累计数应等于全部实际领取异常数");
        } finally {
            manager.close();
        }
    }

    // F04：同阶段 30 秒内重复失败限频，跨窗口后再失败可见；其他阶段首条可见；日志脱敏。
    @Test
    void f04StageRateLimitingAndSanitizedLog() throws Exception {
        Path db = tempDir.resolve("f04.db");
        String secretPrompt = "f04-secret-prompt-must-not-appear";
        String secretSql = "f04-secret-sql-message-must-not-appear";
        AtomicInteger claimFailures = new AtomicInteger();
        AtomicInteger loopFailures = new AtomicInteger();
        AtomicReference<Long> fakeNanos = new AtomicReference<>(0L);
        PrintStream originalErr = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        DurableTaskManager manager = new DurableTaskManager(db,
                prompt -> ExecutionOutcome.completed("ok"), 1);
        try {
            manager.testClaimFailureInjector = () -> {
                claimFailures.incrementAndGet();
                throw new SQLException(secretSql);
            };
            manager.logNanoClock = fakeNanos::get;
            System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
            manager.start();
            waitUntil(() -> claimFailures.get() >= 2, 3000, "同窗口两次领取失败");
            Thread.sleep(50);

            // 阶段之外的其他阶段首条日志不能被领取日志压掉：注入清理失败前先制造一个执行中任务不可行
            //（领取一直在失败），改用准入门注入准入异常——同窗口首条应可见。
            manager.testClaimFailureInjector = null;
            manager.testAdmissionCheckFailureHook = () -> {
                loopFailures.incrementAndGet();
                throw new RuntimeException("admission-secret-exception");
            };
            waitUntil(() -> loopFailures.get() >= 1, 3000, "准入异常应触发");
            Thread.sleep(80);

            // 跨过限频窗口后再失败：领取阶段日志应再次可见。
            fakeNanos.set(TimeUnit.SECONDS.toNanos(31));
            manager.testAdmissionCheckFailureHook = null;
            manager.testClaimFailureInjector = () -> {
                claimFailures.incrementAndGet();
                throw new SQLException(secretSql);
            };
            long logsBefore = manager.claimFailureLogCount();
            long beforeSecondWindow = claimFailures.get();
            manager.testClaimFailureInjector = null; // 先让队列空转，重新装回失败注入
            waitUntil(() -> manager.emptyClaimCount() >= 1, 2000, "恢复一次空领取");
            manager.testClaimFailureInjector = () -> {
                claimFailures.incrementAndGet();
                throw new SQLException(secretSql);
            };
            waitUntil(() -> claimFailures.get() >= beforeSecondWindow + 1, 3000, "跨窗口失败");
            Thread.sleep(100);
            assertTrue(manager.claimFailureLogCount() >= logsBefore + 1,
                    "跨过 30 秒窗口后领取日志应再次输出");
        } finally {
            System.setErr(originalErr);
            manager.close();
        }
        String logged = captured.toString(StandardCharsets.UTF_8);
        assertEquals(2, manager.claimFailureLogCount(), "两个窗口内各输出一条领取日志");
        assertTrue(logged.contains("领取任务异常（SQLException）"), "日志应保留异常类别: " + logged);
        assertTrue(logged.contains("当前 Worker 连续失败"), "日志应使用线程级连续数: " + logged);
        assertTrue(logged.contains("管理器累计领取失败"), "日志应包含管理器累计数: " + logged);
        assertTrue(logged.contains("准入检查异常（RuntimeException）"), "其他阶段首条日志应可见: " + logged);
        assertFalse(logged.contains(secretSql), "日志不得包含原始异常消息");
        assertFalse(logged.contains("admission-secret-exception"), "日志不得包含准入异常原文");
    }

    // F05：准入连续抛 RuntimeException 后恢复：不执行任务、不忙轮询、退避递增、恢复后能领取。
    @Test
    void f05AdmissionFailuresBackOffWithoutBusyPolling() throws Exception {
        Path db = tempDir.resolve("f05.db");
        List<Long> admissionFailureTimes = new CopyOnWriteArrayList<>();
        AtomicInteger executions = new AtomicInteger();
        AtomicReference<Boolean> failing = new AtomicReference<>(true);
        DurableTaskManager manager = new DurableTaskManager(db, prompt -> {
            executions.incrementAndGet();
            return ExecutionOutcome.completed("done:" + prompt);
        }, 1);
        try {
            manager.testAdmissionCheckFailureHook = () -> {
                if (failing.get()) {
                    admissionFailureTimes.add(System.nanoTime());
                    throw new RuntimeException("admission infra failure");
                }
            };
            DurableTask queued = manager.enqueue("queued-before-start"); // 准入注入只影响 Worker 循环，enqueue 正常
            manager.start();
            waitUntil(() -> admissionFailureTimes.size() >= 3, 5000, "准入应持续失败");
            long claimAttemptsDuringFailure = manager.claimAttemptCount();
            Thread.sleep(300);
            assertEquals(claimAttemptsDuringFailure, manager.claimAttemptCount(),
                    "准入未确认时不得查库领取");
            assertEquals(0, executions.get(), "准入失败期间不得执行任务");
            List<Long> times = new ArrayList<>(admissionFailureTimes);
            long gap1 = TimeUnit.NANOSECONDS.toMillis(times.get(1) - times.get(0));
            long gap2 = TimeUnit.NANOSECONDS.toMillis(times.get(2) - times.get(1));
            assertTrue(gap1 >= 70, "首次退避约 100ms，实际 " + gap1 + "ms");
            assertTrue(gap2 >= 150, "第二次退避应递增，实际 " + gap2 + "ms");

            failing.set(false); // 恢复准入
            DurableTask done = awaitTerminal(manager, queued.id(), 5000);
            assertEquals(TaskStatus.COMPLETED, done.status(), "恢复后应能领取并执行任务");
            assertEquals(1, executions.get());
            assertTrue(manager.failureCount(DurableTaskManager.FailureStage.ADMISSION) >= 3);
        } finally {
            manager.close();
        }
    }

    // F06：SQL 与运行时领取失败交替再成功：无重复计数/双重退避，退避封顶，许可一致。
    @Test
    void f06MixedClaimFailuresAlternateAndCap() throws Exception {
        Path db = tempDir.resolve("f06.db");
        AtomicInteger mode = new AtomicInteger(); // 0=SQLException,1=RuntimeException,2=ok
        List<DurableTaskManager.FailureEvent> events = new CopyOnWriteArrayList<>();
        DurableTaskManager manager = new DurableTaskManager(db,
                prompt -> ExecutionOutcome.completed("done:" + prompt), 1);
        try {
            manager.testFailureObserver = events::add;
            manager.testClaimFailureInjector = () -> {
                switch (mode.get()) {
                    case 0 -> throw new SQLException("sql failure");
                    case 1 -> throw new RuntimeException("runtime failure");
                    default -> { }
                }
            };
            manager.start();
            // 前 6 次失败应封顶在 1000ms；交替类型不影响同一连续段。
            waitUntil(() -> events.stream().filter(e -> e.stage() == DurableTaskManager.FailureStage.CLAIM)
                    .count() >= 6, 8000, "应累计 6 次交替领取失败");
            List<DurableTaskManager.FailureEvent> claim = events.stream()
                    .filter(e -> e.stage() == DurableTaskManager.FailureStage.CLAIM).toList();
            for (int i = 0; i < claim.size(); i++) {
                assertEquals(i + 1, claim.get(i).consecutive(), "交替异常类型仍属同一段连续失败");
                long delay = claim.get(i).delayMillis();
                assertTrue(delay <= 1000, "退避必须封顶 1000ms，实际 " + delay);
                assertTrue(delay == Math.min(1000L, 100L << Math.min(i, 4)),
                        "退避序列应为 100/200/400/800/1000/1000");
            }
            mode.set(2);
            DurableTask task = manager.enqueue("after-mixed-failures");
            DurableTask done = awaitTerminal(manager, task.id(), 5000);
            assertEquals(TaskStatus.COMPLETED, done.status());
            assertEquals(6, manager.claimFailureCount(), "每次异常只累计一次，不因阶段重复计数");
            awaitPermitsReturned(manager, 3000);
        } finally {
            manager.close();
        }
    }

    // F07：runner 抛业务异常，下一任务正常：正确终态，不误计领取失败，不重放正文。
    @Test
    void f07BusinessFailureIsNotClaimFailureAndNextTaskRuns() throws Exception {
        Path db = tempDir.resolve("f07.db");
        AtomicInteger executions = new AtomicInteger();
        DurableTaskManager manager = new DurableTaskManager(db, prompt -> {
            executions.incrementAndGet();
            if (prompt.equals("boom")) {
                throw new RuntimeException("business failure body");
            }
            return ExecutionOutcome.completed("done:" + prompt);
        }, 1);
        try {
            manager.start();
            DurableTask bad = manager.enqueue("boom");
            DurableTask badDone = awaitTerminal(manager, bad.id(), 5000);
            assertEquals(TaskStatus.FAILED, badDone.status(), "业务异常应记为 FAILED");
            assertEquals(1, executions.get(), "失败任务正文只执行一次");

            DurableTask good = manager.enqueue("next");
            DurableTask goodDone = awaitTerminal(manager, good.id(), 5000);
            assertEquals(TaskStatus.COMPLETED, goodDone.status(), "下一任务应正常执行");
            assertEquals(2, executions.get());
            assertEquals(0, manager.claimFailureCount(), "业务失败不得计入领取失败");
            assertEquals(0, manager.failureCount(DurableTaskManager.FailureStage.RESULT_PERSISTENCE));
            assertEquals(0, manager.failureCount(DurableTaskManager.FailureStage.CLEANUP));
        } finally {
            manager.close();
        }
    }

    // F08：runner 产生一次副作用后写回失败/写回成功后报错：副作用计数为 1，已成功结果不被改失败。
    @Test
    void f08SideEffectCountedOnceAndResultNotFlipped() throws Exception {
        // 场景 a：写终态前注入失败一次（有限重试后成功）。
        Path dbA = tempDir.resolve("f08a.db");
        AtomicInteger sideEffects = new AtomicInteger();
        AtomicInteger persistFailures = new AtomicInteger();
        DurableTaskManager managerA = new DurableTaskManager(dbA, prompt -> {
            sideEffects.incrementAndGet();
            return ExecutionOutcome.completed("side-effect-result");
        }, 1);
        try {
            managerA.testBeforeTerminalWriteHook = () -> {
                if (persistFailures.getAndIncrement() == 0) {
                    throw new RuntimeException("terminal write infra failure");
                }
            };
            managerA.start();
            DurableTask taskA = managerA.enqueue("side-effect");
            DurableTask doneA = awaitTerminal(managerA, taskA.id(), 5000);
            assertEquals(TaskStatus.COMPLETED, doneA.status(), "有限重试后结果应写入成功");
            assertEquals("side-effect-result", doneA.result());
            assertEquals(1, sideEffects.get(), "正文副作用只发生一次");
            assertTrue(managerA.failureCount(DurableTaskManager.FailureStage.RESULT_PERSISTENCE) >= 1,
                    "结果持久化失败应按阶段计数");
            assertEquals(0, managerA.claimFailureCount());
        } finally {
            managerA.close();
        }

        // 场景 b：写终态成功后报告错误：已成功结果不被改成失败，副作用仍为 1。
        Path dbB = tempDir.resolve("f08b.db");
        AtomicInteger sideEffectsB = new AtomicInteger();
        DurableTaskManager managerB = new DurableTaskManager(dbB, prompt -> {
            sideEffectsB.incrementAndGet();
            return ExecutionOutcome.completed("persisted-ok");
        }, 1);
        try {
            managerB.testAfterTerminalWriteHook = () -> {
                throw new RuntimeException("post-write infra error");
            };
            managerB.start();
            DurableTask taskB = managerB.enqueue("persist");
            DurableTask doneB = awaitTerminal(managerB, taskB.id(), 5000);
            assertEquals(TaskStatus.COMPLETED, doneB.status(), "已成功写入的结果不得被写后异常改成失败");
            assertEquals("persisted-ok", doneB.result());
            assertEquals(1, sideEffectsB.get());
            assertTrue(managerB.failureCount(DurableTaskManager.FailureStage.RESULT_PERSISTENCE) >= 1,
                    "写后异常也应按结果持久化阶段计数");
        } finally {
            managerB.close();
        }
    }

    // F09：清理状态更新失败同时取消/关闭：无死锁、等待有界、不谎报持久化、许可不泄漏。
    @Test
    void f09CleanupFailureWithCancelAndCloseIsBounded() throws Exception {
        Path db = tempDir.resolve("f09.db");
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        DurableTaskManager manager = new DurableTaskManager(db, prompt -> {
            started.countDown();
            release.await(10, TimeUnit.SECONDS);
            return ExecutionOutcome.completed("late");
        }, 1);
        try {
            manager.testBeforeCleanupUpdateHook = state -> {
                throw new RuntimeException("cleanup write failure");
            };
            manager.start();
            DurableTask task = manager.enqueue("cleanup-fail");
            assertTrue(started.await(5, TimeUnit.SECONDS), "任务应开始执行");

            // 取消：清理写库失败不能把取消卡死，也不能谎报已持久化。
            long cancelStart = System.nanoTime();
            assertTrue(manager.cancel(task.id()), "取消应正常返回");
            long cancelMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelStart);
            assertTrue(cancelMs < 4000, "取消等待应有界（cancel+awaitStopped），实际 " + cancelMs + "ms");
            DurableTask canceled = manager.find(task.id()).orElseThrow();
            assertEquals(TaskStatus.CANCELED, canceled.status(), "取消终态不得被清理失败覆盖");
            release.countDown();
            awaitPermitsReturned(manager, 3000);
            assertTrue(manager.failureCount(DurableTaskManager.FailureStage.CLEANUP) >= 1,
                    "清理失败应有阶段计数");

            // 关闭：清理写库失败不影响 close 完成。
            long closeStart = System.nanoTime();
            manager.close();
            long closeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closeStart);
            assertTrue(closeMs < 4000, "close 应在有界时间内完成，实际 " + closeMs + "ms");
        } finally {
            release.countDown();
            manager.close();
        }
    }

    // F10：释放阶段异常与两阶段同时出错：原始故障可定位、释放不重复、状态不可信时不放行新工作。
    @Test
    void f10PermitReleaseFailureSuspendsAndPreservesPrimary() throws Exception {
        // 先验证“票据已取得、RunPermit 尚未构造”窗口：只回退已增加的 activeRuns，并归还票据。
        Path constructionProject = Files.createDirectories(tempDir.resolve("f10-construction-project"));
        AtomicInteger constructionFailures = new AtomicInteger();
        DurableTaskManager construction = new DurableTaskManager(tempDir.resolve("f10-construction.db"),
                prompt -> ExecutionOutcome.completed("done:" + prompt), 1);
        try {
            construction.setWorkspaceRoot(constructionProject);
            construction.testBeforePermitConstructionHook = () -> {
                if (constructionFailures.getAndIncrement() == 0) {
                    throw new RuntimeException("permit construction failure");
                }
            };
            construction.start();
            waitUntil(() -> construction.failureCount(DurableTaskManager.FailureStage.ADMISSION) >= 1,
                    3000, "许可构造异常应按准入阶段记录");
            assertEquals(0, construction.activeRunCount(), "构造失败只回退本轮已增加的 activeRuns");
            assertEquals(0, construction.permitGrantCount(), "尚未构造完成不得计为许可已发放");
            construction.testBeforePermitConstructionHook = null;
            DurableTask recovered = construction.enqueue("after-construction-failure");
            assertEquals(TaskStatus.COMPLETED,
                    awaitTerminal(construction, recovered.id(), 5000).status(), "释放票据后应可恢复执行");
        } finally {
            construction.close();
        }

        // 再验证领取异常与票据释放异常同时出现：两阶段都可定位，票据不重复 close，后续暂停。
        Path db = tempDir.resolve("f10.db");
        DurableTaskManager manager = new DurableTaskManager(db,
                prompt -> ExecutionOutcome.completed("done:" + prompt), 1);
        try {
            Path project = Files.createDirectories(tempDir.resolve("f10-project"));
            manager.setWorkspaceRoot(project);
            AtomicReference<Throwable> primary = new AtomicReference<>();
            AtomicInteger ticketCloses = new AtomicInteger();
            manager.testBeforeTicketCloseHook = () -> {
                if (ticketCloses.incrementAndGet() == 1) {
                    throw new RuntimeException("ticket release failure");
                }
            };
            manager.testClaimFailureInjector = () -> {
                if (primary.get() == null) {
                    primary.set(new SQLException("primary claim failure"));
                }
                if (primary.get() != null) {
                    throw (SQLException) primary.get();
                }
            };
            manager.start();
            waitUntil(() -> manager.failureCount(DurableTaskManager.FailureStage.PERMIT_RELEASE) >= 1,
                    5000, "应观察到许可释放失败");
            waitUntil(manager::shouldRejectNewTasks, 2000, "票据释放失败后应暂停准入");
            Thread.sleep(500);

            long grants = manager.permitGrantCount();
            long closes = manager.permitCloseCount();
            assertEquals(grants, closes, "许可发放与归还计数应一致（票据失败不重复 close）");
            assertNotNull(manager.admissionReason(),
                    "票据释放失败后应给出暂停原因");
            // 票据释放失败已置暂停原因：不得继续放行新工作。
            long claimAttempts = manager.claimAttemptCount();
            Thread.sleep(400);
            assertEquals(claimAttempts, manager.claimAttemptCount(),
                    "工作区状态不可信时不得继续领取任务");
            assertTrue(manager.shouldRejectNewTasks(),
                    "票据释放失败后新任务也应被拒绝");
        } finally {
            manager.testBeforeTicketCloseHook = null;
            manager.close();
        }
    }

    // F11：领取提交后读回异常：不留下无人执行却持续续租的登记，不重复执行。
    @Test
    void f11PostCommitReadFailureLeavesNoPhantomRun() throws Exception {
        Path db = tempDir.resolve("f11.db");
        AtomicInteger executions = new AtomicInteger();
        AtomicReference<Boolean> inject = new AtomicReference<>(false);
        DurableTaskManager manager = new DurableTaskManager(db, prompt -> {
            executions.incrementAndGet();
            return ExecutionOutcome.completed("done:" + prompt);
        }, 1);
        try {
            manager.testAfterClaimCommitHook = () -> {
                if (inject.get()) {
                    inject.set(false);
                    throw new RuntimeException("post-commit readback failure");
                }
            };
            manager.start();
            inject.set(true);
            DurableTask task = manager.enqueue("phantom-check");
            // 提交后异常时行已是 RUNNING，但内存登记尚未创建：不能假装未领取后立刻再执行。
            waitUntil(() -> manager.failureCount(DurableTaskManager.FailureStage.CLAIM) >= 1,
                    3000, "提交后异常应被记录");
            Thread.sleep(500);
            DurableTask uncertain = manager.find(task.id()).orElseThrow();
            assertEquals(TaskStatus.RUNNING, uncertain.status(),
                    "提交结果不确定时应保留 RUNNING/租约证据，不能擅自重新入队");
            assertEquals(0, executions.get(), "未进入 runner，不能产生业务副作用或重复执行");
            assertEquals(0, manager.runningTaskCount(),
                    "提交后异常不得留下无人执行却持续续租的内存登记");
            manager.renewLeasesOnceForTest(); // 无登记，不续租、不抛异常
            assertEquals(TaskStatus.RUNNING, manager.find(task.id()).orElseThrow().status());
        } finally {
            manager.close();
        }
    }

    // F12：空闲、退避和任务执行中分别关闭：退出及时、取消不影响其他 Worker、关闭后不再领取。
    @Test
    void f12CloseDuringIdleBackoffAndTaskExecution() throws Exception {
        // a) 空闲等待中关闭。
        DurableTaskManager idle = new DurableTaskManager(tempDir.resolve("f12a.db"),
                prompt -> ExecutionOutcome.completed("never"), 1);
        try {
            idle.setIdleWaitMillis(10_000L);
            idle.start();
            waitUntil(() -> idle.idleWaitBlockCount() >= 1, 2000, "应进入空闲等待");
            long t0 = System.nanoTime();
            idle.close();
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) < 1000, "close 应打断空闲等待");
        } finally {
            idle.close();
        }

        // b) 领取失败退避中关闭。
        DurableTaskManager backoff = new DurableTaskManager(tempDir.resolve("f12b.db"),
                prompt -> ExecutionOutcome.completed("never"), 1);
        try {
            backoff.testClaimFailureInjector = () -> {
                throw new SQLException("persistent");
            };
            backoff.start();
            waitUntil(() -> backoff.claimFailureCount() >= 1, 2000, "应触发领取退避");
            long t1 = System.nanoTime();
            backoff.close();
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1) < 1000, "close 应打断退避等待");
        } finally {
            backoff.close();
        }

        // c) 任务执行中关闭：取消请求送达执行线程，其他 Worker 不被波及，关闭后不再领取。
        Path db = tempDir.resolve("f12c.db");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger executions = new AtomicInteger();
        DurableTaskManager running = new DurableTaskManager(db, prompt -> {
            executions.incrementAndGet();
            entered.countDown();
            release.await(10, TimeUnit.SECONDS);
            return new ExecutionOutcome(ExecutionOutcome.Reason.CANCELLED, "cancelled body");
        }, 1);
        try {
            running.start();
            DurableTask task = running.enqueue("in-flight");
            assertTrue(entered.await(5, TimeUnit.SECONDS), "任务应开始执行");
            long t2 = System.nanoTime();
            Thread closer = new Thread(running::close);
            closer.start();
            closer.join(3000);
            assertFalse(closer.isAlive(), "close 不应被执行中的任务卡死");
            release.countDown();
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t2) < 3500);
            // close 已关闭当前连接，使用同库的新管理器只读核对终态。
            try (DurableTaskManager verifier = new DurableTaskManager(db,
                    prompt -> ExecutionOutcome.completed("unused"), 1)) {
                DurableTask after = verifier.find(task.id()).orElseThrow();
                assertEquals(TaskStatus.CANCELED, after.status(), "执行中任务应按取消收尾");
                assertEquals(1, executions.get());
                // 关闭后不再领取：经 verifier 入队，但不启动 verifier，已关闭管理器不能执行。
                DurableTask queued = verifier.enqueue("after-close");
                Thread.sleep(500);
                assertEquals(1, executions.get(), "关闭后的管理器不得执行新任务");
                assertEquals(TaskStatus.ENQUEUED, verifier.find(queued.id()).orElseThrow().status());
            }
        } finally {
            release.countDown();
            running.close();
        }
        waitUntil(() -> liveWorkerThreads() == 0, 2000, "关闭后工作线程应退出");
    }

    // F13：上轮空闲和恢复保护回归：本地通知不丢失、300ms 复查、阻塞期不领取、跨实例发现保留。
    @Test
    void f13IdleAndRecoveryProtectionsStillHold() throws Exception {
        Path db = tempDir.resolve("f13.db");
        CountDownLatch executed = new CountDownLatch(1);
        DurableTaskManager manager = new DurableTaskManager(db, prompt -> {
            executed.countDown();
            return ExecutionOutcome.completed("done:" + prompt);
        }, 1);
        try {
            manager.start();
            waitUntil(() -> manager.idleWaitBlockCount() >= 1, 2000, "应进入空闲等待");
            long attemptsBefore = manager.claimAttemptCount();
            Thread.sleep(1500);
            long attempts = manager.claimAttemptCount() - attemptsBefore;
            assertTrue(attempts >= 1 && attempts <= 12,
                    "默认 300ms 空闲复查节奏应保留，1.5 秒内 " + attempts + " 次");

            // 本地入队唤醒不丢失。
            DurableTask task = manager.enqueue("local-wake");
            long wakeStart = System.nanoTime();
            assertTrue(executed.await(3, TimeUnit.SECONDS), "本地入队应立即唤醒执行");
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - wakeStart) < 3000);
            DurableTask done = awaitTerminal(manager, task.id(), 3000);
            assertEquals(TaskStatus.COMPLETED, done.status());

            // 阻塞期不领取。
            manager.blockAdmission("f13 恢复中");
            Thread.sleep(400);
            long blockedAttempts = manager.claimAttemptCount();
            Thread.sleep(400);
            assertEquals(blockedAttempts, manager.claimAttemptCount(), "阻塞期不得领取");

            // 跨实例发现能力保留：第二个未启动实例只负责写同一个 SQLite，不会发出主 manager 的本地通知。
            manager.openAdmission();
            waitUntil(() -> manager.idleWaitBlockCount() >= 1, 2000, "恢复等待");
            try (DurableTaskManager second = new DurableTaskManager(db,
                    prompt -> ExecutionOutcome.completed("unused"), 1)) {
                DurableTask cross = second.enqueue("cross-instance");
                long crossStart = System.nanoTime();
                waitUntil(() -> manager.find(cross.id()).orElseThrow().terminal(), 4000,
                        "跨实例任务应被有界发现");
                assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - crossStart) < 4000);
                assertEquals(TaskStatus.COMPLETED, manager.find(cross.id()).orElseThrow().status());
            }
        } finally {
            manager.close();
        }
    }

    // === 辅助 ===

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
