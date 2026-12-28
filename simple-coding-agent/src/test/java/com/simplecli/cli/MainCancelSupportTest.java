package com.simplecli.cli;

import com.simplecli.agent.ExecutionOutcome;
import com.simplecli.ai.runtime.CancellationContext;
import com.simplecli.runtime.RootTaskScope;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CancellationException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 钉住 CLI 取消边界（CliTerminalInput.runOutcomeWithCancelSupport）的现状语义：
 * 四类停止条件到 ExecutionOutcome 的映射、令牌在工作线程上的绑定传播、
 * root==null 时调用线程上下文的清理。阶段 5 抽统一执行服务后这些语义必须逐字不变。
 */
class MainCancelSupportTest {
    @TempDir Path temp;
    private String originalHome;
    private String originalLogDir;

    @BeforeEach void isolate() {
        originalHome = System.getProperty("user.home");
        originalLogDir = System.getProperty("simplecli.log.dir");
        System.setProperty("simplecli.log.dir", Path.of("target", "cancel-support-test-logs")
                .toAbsolutePath().toString());
        System.setProperty("user.home", temp.resolve("home").toString());
    }

    @AfterEach void restore() {
        Thread.interrupted();
        if (originalHome == null) System.clearProperty("user.home");
        else System.setProperty("user.home", originalHome);
        if (originalLogDir == null) System.clearProperty("simplecli.log.dir");
        else System.setProperty("simplecli.log.dir", originalLogDir);
    }

    @Test void busyInputReaderRetainsTextAndRespectsApprovalLock() throws Exception {
        try (var reader = new org.jline.utils.NonBlockingPumpReader()) {
            var terminal = (org.jline.terminal.Terminal) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[]{org.jline.terminal.Terminal.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "enterRawMode" -> new org.jline.terminal.Attributes();
                        case "reader" -> reader;
                        case "setAttributes" -> null;
                        default -> throw new UnsupportedOperationException(method.getName());
                    });
            reader.getWriter().write("ab\r");
            reader.getWriter().flush();
            var input = new com.simplecli.runtime.InteractiveInput();
            try (var root = new RootTaskScope()) {
                root.attachInteractiveInput(input);
                try (var watch = new CliTerminalInput.EscCancelWatch(terminal, null, root)) {
                    CountDownLatch locked = new CountDownLatch(1);
                    CountDownLatch done = new CountDownLatch(1);
                    Thread approval = new Thread(() -> com.simplecli.tui.TerminalInputLock.exclusive(() -> {
                        locked.countDown();
                        try { done.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                        return null;
                    }));
                    approval.start();
                    try {
                        assertTrue(locked.await(5, TimeUnit.SECONDS));
                        assertFalse(watch.poll());
                        assertNull(input.next());
                        assertEquals(3, reader.available());
                    } finally {
                        done.countDown();
                        approval.join(5000);
                    }
                    String queued = null;
                    for (int i = 0; i < 20 && queued == null; i++) {
                        assertFalse(watch.poll());
                        queued = input.next();
                    }
                    assertEquals("ab", queued);
                }
            }
        }
    }

    @Test void taskOutcomePassesThroughUnchanged() throws Exception {
        ExecutionOutcome completed = ExecutionOutcome.completed("done");
        assertEquals(completed, run(null, () -> completed));
    }

    @Test void taskThrownCancellationBecomesCancelledOutcome() throws Exception {
        ExecutionOutcome outcome = run(null, () -> {
            throw new CancellationException("task cancelled itself");
        });
        assertEquals(ExecutionOutcome.Reason.CANCELLED, outcome.reason());
        assertEquals("⏹️ 已取消当前任务。", outcome.displayContent());
    }

    @Test void rootRequestBudgetBecomesExplicitBudgetReason() throws Exception {
        ExecutionOutcome outcome = run(null, () -> {
            throw new RootTaskScope.RootRequestBudgetExceededException();
        });
        assertEquals(ExecutionOutcome.Reason.MODEL_REQUEST_BUDGET_EXCEEDED, outcome.reason());
        assertEquals("⚠️ 根任务模型请求预算已耗尽。", outcome.displayContent());
    }

    @Test void genericFailureBecomesExecutionErrorWithMessage() throws Exception {
        ExecutionOutcome outcome = run(null, () -> {
            throw new IllegalStateException("boom");
        });
        assertEquals(ExecutionOutcome.Reason.EXECUTION_ERROR, outcome.reason());
        assertEquals("❌ 执行失败: boom", outcome.displayContent());
    }

    @Test void interruptingTheWaitingThreadCancelsAndReturnsCancelled() throws Exception {
        CountDownLatch taskStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Callable<ExecutionOutcome> blocking = () -> {
            taskStarted.countDown();
            assertTrue(release.await(20, TimeUnit.SECONDS), "test must be interrupted before release");
            return ExecutionOutcome.completed("late");
        };
        // 监视线程等任务真正开跑后中断等待中的测试线程，钉住等待分支的 InterruptedException 语义
        Thread caller = Thread.currentThread();
        Thread watcher = new Thread(() -> {
            try {
                if (!taskStarted.await(5, TimeUnit.SECONDS)) return;
                Thread.sleep(150);
                caller.interrupt();
            } catch (InterruptedException ignored) {
            }
        }, "test-interrupter");
        watcher.setDaemon(true);
        watcher.start();
        try {
            ExecutionOutcome outcome = run(null, blocking);
            assertEquals(ExecutionOutcome.Reason.CANCELLED, outcome.reason());
            assertEquals("⏹️ 已取消当前任务。", outcome.displayContent());
            assertTrue(Thread.currentThread().isInterrupted(), "中断位必须恢复保留");
        } finally {
            release.countDown();
            watcher.join(1000);
        }
    }

    @Test void adHocRunBindsTokenOnWorkerThreadAndClearsCallerContextAfter() throws Exception {
        AtomicReference<Object> seenInWorker = new AtomicReference<>();
        run(null, () -> {
            seenInWorker.set(CancellationContext.current());
            return ExecutionOutcome.completed("ok");
        });
        assertNotNull(seenInWorker.get(), "工作线程必须绑定到本任务的取消令牌");
        assertNull(CancellationContext.current(), "root==null 时返回后调用线程上下文必须清理");
    }

    @Test void providedRootTokenReachesWorkerThreadUntouched() throws Exception {
        try (RootTaskScope root = new RootTaskScope()) {
            AtomicReference<Object> seenInWorker = new AtomicReference<>();
            run(root, () -> {
                seenInWorker.set(CancellationContext.current());
                return ExecutionOutcome.completed("ok");
            });
            assertSame(root.token(), seenInWorker.get(), "传入根任务时工作线程必须绑定它的令牌");
        }
    }

    private static ExecutionOutcome run(RootTaskScope root, Callable<ExecutionOutcome> task) throws Exception {
        Method method = CliTerminalInput.class.getDeclaredMethod("runOutcomeWithCancelSupport",
                org.jline.terminal.Terminal.class, PrintStream.class, RootTaskScope.class, Callable.class);
        method.setAccessible(true);
        PrintStream sink = new PrintStream(new ByteArrayOutputStream());
        try {
            return (ExecutionOutcome) method.invoke(null, null, sink, root, task);
        } catch (InvocationTargetException failure) {
            if (failure.getCause() instanceof Exception cause) throw cause;
            throw failure;
        }
    }
}
