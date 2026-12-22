package com.simplecli.tool;

import com.simplecli.ai.runtime.CancellationContext;
import com.simplecli.ai.runtime.CancellationToken;
import com.simplecli.core.ToolExecutionResult;
import com.simplecli.core.ToolInvocation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;

/**
 * 把一批工具调用按输入顺序分成只读段、确定无需审批的内置写段，以及逐个执行的屏障。
 * 段与段不重叠；浏览器整批串行规则仍由 ToolRegistry 在进入本类之前处理。
 */
final class ToolExecutionScheduler {
    private static final int MAX_QUEUED_WRITES = 256;
    private final ToolRegistry registry;
    private final ToolAccessResolver resolver;

    ToolExecutionScheduler(ToolRegistry registry) {
        this.registry = registry;
        this.resolver = new ToolAccessResolver(registry);
    }

    List<ToolExecutionResult> execute(List<ToolInvocation> invocations) {
        // Pi 式两阶段：先整批只读准备（不执行任何工具），再按原输入顺序切段执行。
        List<PreparedCall> plan = preparePlan(invocations);
        ToolExecutionResult[] results = new ToolExecutionResult[plan.size()];
        int cursor = 0;
        while (cursor < plan.size()) {
            PreparedCall first = plan.get(cursor);
            if (first.kind() == CallKind.READ) {
                int end = contiguousEnd(plan, cursor, CallKind.READ);
                executeReads(plan.subList(cursor, end), results);
                cursor = end;
            } else if (first.kind() == CallKind.WRITE) {
                int end = contiguousEnd(plan, cursor, CallKind.WRITE);
                executeWrites(plan.subList(cursor, end), results);
                cursor = end;
            } else {
                List<ToolExecutionResult> executed =
                        registry.executeSerially(List.of(first.invocation()));
                store(results, plan.subList(cursor, cursor + 1), executed);
                cursor++;
            }
        }
        return List.of(results);
    }

    /** 准备整批调用：只读判断类型和资源身份，不进入审批、命令、MCP 或工具执行入口。 */
    private List<PreparedCall> preparePlan(List<ToolInvocation> invocations) {
        List<PreparedCall> plan = new ArrayList<>(invocations.size());
        for (int index = 0; index < invocations.size(); index++) {
            ToolInvocation invocation = invocations.get(index);
            if (ToolRegistry.isParallelSafeTool(invocation.name())) {
                plan.add(new PreparedCall(index, invocation, CallKind.READ, null));
                continue;
            }
            ToolAccessResolver.WriteTarget target = resolver.resolve(invocation);
            plan.add(new PreparedCall(index, invocation,
                    target == null ? CallKind.SERIAL : CallKind.WRITE, target));
        }
        return List.copyOf(plan);
    }

    private static int contiguousEnd(List<PreparedCall> plan, int start, CallKind kind) {
        int end = start;
        while (end < plan.size() && plan.get(end).kind() == kind) {
            end++;
        }
        return end;
    }

    private void executeReads(List<PreparedCall> calls, ToolExecutionResult[] results) {
        List<ToolInvocation> invocations = calls.stream().map(PreparedCall::invocation).toList();
        store(results, calls, registry.flushReadOnlyRun(new ArrayList<>(invocations)));
    }

    private void executeWrites(List<PreparedCall> calls, ToolExecutionResult[] results) {
        List<PendingWrite> run = calls.stream()
                .map(call -> new PendingWrite(call.invocation(), call.target()))
                .toList();
        List<ToolExecutionResult> executed;
        if (run.stream().anyMatch(write -> write.target().guard() != registry.pathGuard())) {
            executed = run.stream().map(write -> ToolRegistry.failed(write.invocation(),
                    "准备后工作区已变化，未执行文件修改")).toList();
        } else if (run.stream().map(write -> write.target().key()).distinct().count() == 1) {
            // 单一资源仍直调，不创建线程池也不改变原有同文件的串行时序。
            executed = registry.executeSerially(run.stream().map(PendingWrite::invocation).toList());
        } else {
            executed = executeWriteSegment(run);
        }
        store(results, calls, executed);
    }

    /** 结果按原输入索引回填，不依赖任务完成顺序或段的拼接顺序。 */
    private static void store(ToolExecutionResult[] results, List<PreparedCall> calls,
                              List<ToolExecutionResult> executed) {
        for (int i = 0; i < calls.size(); i++) {
            ToolExecutionResult result = i < executed.size()
                    ? executed.get(i)
                    : ToolRegistry.failed(calls.get(i).invocation(), "执行器未返回对应结果");
            results[calls.get(i).index()] = result;
        }
    }

    private List<ToolExecutionResult> executeWriteSegment(List<PendingWrite> batch) {
        long timeoutSeconds = registry.toolBatchTimeoutSeconds();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        BiFunction<String, String, String> recheck = registry.currentArgumentRecheck();
        CancellationToken token = CancellationContext.currentThreadToken();
        var guard = batch.get(0).target().guard();
        if (registry.pathGuard() != guard) {
            return batch.stream().map(write -> ToolRegistry.failed(write.invocation(),
                    "准备后工作区已变化，未执行文件修改")).toList();
        }
        WriteCoordinator coordinator = WriteCoordinator.forRoot(guard.getRootPath());
        WriteCoordinator.BatchPermit permit;
        try {
            permit = coordinator.openBatchPermit(
                    batch.stream().map(write -> write.target().key())
                            .collect(java.util.stream.Collectors.toSet()), deadline,
                    () -> registry.pathGuard() == guard);
        } catch (IllegalStateException unavailable) {
            if (System.nanoTime() >= deadline) {
                return batch.stream().map(write -> ToolRegistry.timedOut(
                        write.invocation(), registry.toolBatchTimeoutSeconds())).toList();
            }
            return batch.stream().map(write -> ToolRegistry.failed(write.invocation(),
                    unavailable.getMessage() == null ? "等待写入锁失败" : unavailable.getMessage())).toList();
        }
        try {
            return runWriteSegment(batch, recheck, token, deadline, permit, guard);
        } finally {
            // 工作线程的完成信号只在执行体、回调与文件锁释放后发布；由获锁的协调线程关闭。
            if (permit != null) permit.close();
        }
    }

    private List<ToolExecutionResult> runWriteSegment(List<PendingWrite> batch,
            BiFunction<String, String, String> recheck, CancellationToken token, long deadline,
            WriteCoordinator.BatchPermit permit, com.simplecli.policy.PathGuard guard) {
        int parallelism = Math.min(batch.size(), ToolRegistry.MAX_PARALLEL_TOOLS);
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                parallelism, parallelism, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(MAX_QUEUED_WRITES),
                runnable -> {
                    Thread thread = new Thread(runnable, "simplecli-write-executor");
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        AtomicBoolean stopping = new AtomicBoolean(false);
        List<WriteTask> tasks = new ArrayList<>(batch.size());
        // 按输入顺序一次算出每个任务要等待的前置下标；独立资源没有前置，直接进入有界执行器。
        List<List<Integer>> predecessors = DependencyPlanner.plan(
                batch.stream().map(PendingWrite::target).toList());
        try {
            for (int index = 0; index < batch.size(); index++) {
                PendingWrite write = batch.get(index);
                WriteTask task = new WriteTask(write.invocation(), write.target());
                tasks.add(task);
                List<Integer> blocking = predecessors.get(index);
                if (blocking.isEmpty()) {
                    submit(task, executor, recheck, token, deadline, stopping, permit, guard);
                } else {
                    CompletableFuture<?>[] waits = blocking.stream()
                            .map(previousIndex -> tasks.get(previousIndex).result)
                            .toArray(CompletableFuture[]::new);
                    CompletableFuture.allOf(waits).whenComplete((ignored, error) ->
                            submit(task, executor, recheck, token, deadline, stopping, permit, guard));
                }
            }
            List<ToolExecutionResult> results = new ArrayList<>(Collections.nCopies(batch.size(), null));
            for (int i = 0; i < tasks.size(); i++) {
                WriteTask task = tasks.get(i);
                long remaining = deadline - System.nanoTime();
                if (!task.result.isDone() && remaining > 0) {
                    try {
                        task.result.get(remaining, TimeUnit.NANOSECONDS);
                    } catch (TimeoutException ignored) {
                        // 截止时刻之后只停止尚未真正开始的任务；已开始写入必须等其退出。
                    } catch (ExecutionException unexpected) {
                        task.result.complete(ToolRegistry.failed(task.invocation, "写入任务执行失败"));
                    }
                }
                if (!task.result.isDone() && task.claimed.compareAndSet(false, true)) {
                    task.result.complete(ToolRegistry.timedOut(task.invocation, registry.toolBatchTimeoutSeconds()));
                }
                results.set(i, task.result.join()); // 已开始的真实写入完成后才放行下一个段
            }
            return results;
        } catch (InterruptedException interrupted) {
            // 不能以 Future.cancel 的完成状态代替写入体退出。先禁止排队任务启动，
            // 再中断正在等待锁的工作线程，最后不带中断标记等待已启动的写入真正退出。
            stopping.set(true);
            Thread.interrupted();
            executor.shutdownNow();
            for (WriteTask task : tasks) {
                if (task.claimed.compareAndSet(false, true)) {
                    task.result.complete(ToolRegistry.failed(task.invocation, "工具批次执行被中断"));
                }
            }
            List<ToolExecutionResult> completed = tasks.stream().map(task -> task.result.join()).toList();
            Thread.currentThread().interrupt();
            return completed;
        } finally {
            stopping.set(true);
            executor.shutdownNow();
        }
    }

    private void submit(WriteTask task, ExecutorService executor,
                        BiFunction<String, String, String> recheck, CancellationToken token,
                        long deadline, AtomicBoolean stopping, WriteCoordinator.BatchPermit permit,
                        com.simplecli.policy.PathGuard guard) {
        if (stopping.get() || System.nanoTime() >= deadline
                || Thread.currentThread().isInterrupted() || (token != null && token.isCancelled())) {
            if (task.claimed.compareAndSet(false, true)) {
                task.result.complete(stopping.get() || (token != null && token.isCancelled())
                        ? ToolRegistry.failed(task.invocation, "用户取消了此次工具调用")
                        : ToolRegistry.timedOut(task.invocation, registry.toolBatchTimeoutSeconds()));
            }
            return;
        }
        try {
            executor.execute(() -> {
                if (!task.claimed.compareAndSet(false, true)) return;
                ToolExecutionResult result;
                try {
                    result = runWrite(task.invocation, recheck, token, deadline, permit, guard);
                } catch (Throwable unexpected) {
                    result = ToolRegistry.failed(task.invocation,
                            unexpected.getMessage() == null ? "未知错误" : unexpected.getMessage());
                }
                // 资源释放信号：工具执行、写后回调和锁释放均结束，才会唤醒依赖任务。
                task.result.complete(result);
            });
        } catch (RejectedExecutionException rejected) {
            if (task.claimed.compareAndSet(false, true)) {
                task.result.complete(ToolRegistry.failed(task.invocation, "写入任务提交被拒绝（队列已满）"));
            }
        }
    }

    private ToolExecutionResult runWrite(ToolInvocation invocation,
                                         BiFunction<String, String, String> recheck,
                                         CancellationToken token, long deadline,
                                         WriteCoordinator.BatchPermit permit,
                                         com.simplecli.policy.PathGuard guard) {
        if (System.nanoTime() >= deadline) {
            return ToolRegistry.timedOut(invocation, registry.toolBatchTimeoutSeconds());
        }
        if (Thread.currentThread().isInterrupted() || (token != null && token.isCancelled())) {
            return ToolRegistry.failed(invocation, "用户取消了此次工具调用");
        }
        // setProjectPath 在准备与实际执行间改变工作区时，禁止使用旧工作区的文件凭证。
        if (registry.pathGuard() != guard) {
            return ToolRegistry.failed(invocation, "写入期间工作区已变化，未执行文件修改");
        }
        long started = System.nanoTime();
        try (CancellationContext.Scope scope = token == null ? null : CancellationContext.bind(token);
             WriteCoordinator.Scope batchScope = permit == null ? null : WriteCoordinator.bindBatchPermit(permit)) {
            ToolOutput output = registry.withArgumentRecheck(recheck,
                    () -> registry.executeToolOutput(invocation.name(), invocation.argumentsJson()));
            return ToolRegistry.completed(invocation, output,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        }
    }

    private record PendingWrite(ToolInvocation invocation, ToolAccessResolver.WriteTarget target) {}

    private enum CallKind { READ, WRITE, SERIAL }

    /** 准备阶段的结果：原输入索引、执行类型和可确认安全写入的资源身份。 */
    private record PreparedCall(int index, ToolInvocation invocation, CallKind kind,
                                ToolAccessResolver.WriteTarget target) {}

    private static final class WriteTask {
        final ToolInvocation invocation;
        final ToolAccessResolver.WriteTarget target;
        final CompletableFuture<ToolExecutionResult> result = new CompletableFuture<>();
        /** CAS 领取：协调线程可在工作线程开始前领取并止损，避免超时后的迟到写入。 */
        final AtomicBoolean claimed = new AtomicBoolean(false);

        WriteTask(ToolInvocation invocation, ToolAccessResolver.WriteTarget target) {
            this.invocation = invocation;
            this.target = target;
        }
    }
}
