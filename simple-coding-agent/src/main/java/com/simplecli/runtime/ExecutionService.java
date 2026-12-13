package com.simplecli.runtime;

import com.simplecli.agent.ExecutionOutcome;
import com.simplecli.ai.runtime.CancellationContext;
import com.simplecli.ai.runtime.CancellationToken;
import com.simplecli.observability.LangfuseTelemetry;

import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 统一执行服务：把一次任务执行包进根任务（预算、取消、验收都挂在根任务上），
 * 把停止条件统一映射成明确的 ExecutionOutcome。CLI、后台任务、HTTP、全屏 TUI 和微信
 * 的执行都从这里进；各渠道的交互差异（ESC 取消监听、确认界面、无界面直跑）通过参数保留。
 *
 * 预算停止保留正文与验收，只把原因改写成明确的预算终止，不被通用执行错误覆盖。
 */
public final class ExecutionService {
    private ExecutionService() {
    }

    /** 会话侧任务体：与现有 Agent 入口一致，只抛非受检异常，停止条件由服务统一归类。 */
    @FunctionalInterface
    public interface OutcomeTask {
        ExecutionOutcome run();
    }

    /** 交互渠道的取消监听：任务运行期间在等待线程上轮询。无交互界面的渠道传 null。 */
    public interface CancelWatch {
        /** 监听是否可用（如 raw mode 进入失败时为 false，靠 Ctrl+C 退出）。 */
        boolean active();

        /** 监听一轮；返回 true 表示用户请求取消。 */
        boolean poll();

        /** 结束监听，恢复终端状态。 */
        void close();
    }

    /**
     * 无界面执行：调用线程直接执行任务。调用方已建根任务（每个 turn / 每个后台任务一个）
     * 时直接沿用，异常照原样抛给调用方归类；没有根任务时创建一次并统一映射停止条件。
     */
    public static ExecutionOutcome runHeadless(OutcomeTask task) {
        RootTaskScope existing = RootTaskScope.current();
        if (existing != null) {
            return rewriteBudgetStop(task.run(), existing);
        }
        try (RootTaskScope root = new RootTaskScope()) {
            ExecutionOutcome outcome;
            try {
                outcome = root.run(task::run);
            } catch (CancellationException cancelled) {
                outcome = new ExecutionOutcome(ExecutionOutcome.Reason.CANCELLED, "⏹️ 已取消当前任务。");
            } catch (RootTaskScope.RootRequestBudgetExceededException budget) {
                outcome = new ExecutionOutcome(ExecutionOutcome.Reason.MODEL_REQUEST_BUDGET_EXCEEDED,
                        "⚠️ 根任务模型请求预算已耗尽。");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                outcome = new ExecutionOutcome(ExecutionOutcome.Reason.CANCELLED, "⏹️ 已取消当前任务。");
            } catch (Exception failure) {
                outcome = new ExecutionOutcome(ExecutionOutcome.Reason.EXECUTION_ERROR,
                        "❌ 执行失败: " + failure.getMessage());
            }
            root.confirmStopped();
            return rewriteBudgetStop(outcome, root);
        }
    }

    /**
     * 渠道已安排好执行线程时，在该线程绑定本轮根任务并统一处理停止原因。
     * 调用方持有 root 以响应取消，并在结果发布后确认停止。
     */
    public static ExecutionOutcome runScoped(RootTaskScope root, Callable<ExecutionOutcome> task) {
        try {
            return finishOutcome(root.run(task), root);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new ExecutionOutcome(ExecutionOutcome.Reason.CANCELLED, "已取消当前任务。");
        } catch (CancellationException cancelled) {
            return new ExecutionOutcome(ExecutionOutcome.Reason.CANCELLED, "已取消当前任务。");
        } catch (RootTaskScope.RootRequestBudgetExceededException budget) {
            return rewriteBudgetStop(new ExecutionOutcome(ExecutionOutcome.Reason.MODEL_REQUEST_BUDGET_EXCEEDED,
                    "⚠️ 根任务模型请求预算已耗尽。"), root);
        } catch (Exception failure) {
            if (root.token().isCancelled()) {
                return new ExecutionOutcome(ExecutionOutcome.Reason.CANCELLED, "已取消当前任务。");
            }
            String message = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
            return new ExecutionOutcome(ExecutionOutcome.Reason.EXECUTION_ERROR, "执行失败: " + message);
        }
    }

    /**
     * 交互执行：任务切到独立线程执行，等待线程监听取消（CLI 的 ESC 轮询）。
     * raw mode 的进出由 CancelWatch 实现；无监听（watch 为 null）时原地等待任务完成。
     */
    public static ExecutionOutcome runInteractive(CancelWatch watch, RootTaskScope root,
                                                   Callable<ExecutionOutcome> task) {
        CancellationToken token = root == null ? CancellationContext.startRun() : root.token();
        ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "simplecli-agent-runner");
            thread.setDaemon(true);
            return thread;
        });
        Future<ExecutionOutcome> future = executor.submit(LangfuseTelemetry.wrap(() -> {
            try (CancellationContext.Scope ignored = CancellationContext.bind(token)) {
                return task.call();
            }
        }));
        try {
            while (!future.isDone()) {
                if (watch != null && watch.active() && watch.poll()) {
                    token.cancel();
                    future.cancel(true);
                    executor.shutdownNow();
                    return new ExecutionOutcome(ExecutionOutcome.Reason.CANCELLED, "⏹️ 已请求取消当前任务。");
                }
                try {
                    return finishOutcome(future.get(150, TimeUnit.MILLISECONDS), root);
                } catch (java.util.concurrent.TimeoutException ignored) {
                    // 继续监听
                }
            }
            return finishOutcome(future.get(), root);
        } catch (CancellationException e) {
            return new ExecutionOutcome(ExecutionOutcome.Reason.CANCELLED, "⏹️ 已取消当前任务。");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            token.cancel();
            future.cancel(true);
            return new ExecutionOutcome(ExecutionOutcome.Reason.CANCELLED, "⏹️ 已取消当前任务。");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (token.isCancelled() || cause instanceof CancellationException) {
                return new ExecutionOutcome(ExecutionOutcome.Reason.CANCELLED, "⏹️ 已取消当前任务。");
            }
            if (cause instanceof RootTaskScope.RootRequestBudgetExceededException) {
                return finishOutcome(new ExecutionOutcome(ExecutionOutcome.Reason.MODEL_REQUEST_BUDGET_EXCEEDED,
                        "⚠️ 根任务模型请求预算已耗尽。"), root);
            }
            String message = cause == null || cause.getMessage() == null ? "未知错误" : cause.getMessage();
            return new ExecutionOutcome(ExecutionOutcome.Reason.EXECUTION_ERROR, "❌ 执行失败: " + message);
        } finally {
            if (watch != null) {
                watch.close();
            }
            if (root == null) CancellationContext.clear(token);
            executor.shutdownNow();
            if (root != null && token.isCancelled()) {
                try {
                    executor.awaitTermination(2, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private static ExecutionOutcome finishOutcome(ExecutionOutcome outcome, RootTaskScope root) {
        if (root == null) {
            return outcome;
        }
        if (root.token().isCancelled() && outcome.reason() != ExecutionOutcome.Reason.CANCELLED) {
            return new ExecutionOutcome(ExecutionOutcome.Reason.CANCELLED,
                    outcome.content(), outcome.displayContent(), outcome.acceptance());
        }
        return rewriteBudgetStop(outcome, root);
    }

    /** 预算耗尽时保留正文与验收，只把原因改写成明确的预算终止，不被通用执行错误覆盖。 */
    private static ExecutionOutcome rewriteBudgetStop(ExecutionOutcome outcome, RootTaskScope scope) {
        if (scope.admissionBlocked() && outcome.reason() != ExecutionOutcome.Reason.CANCELLED) {
            return new ExecutionOutcome(scope.requestLimitReached()
                    ? ExecutionOutcome.Reason.MODEL_REQUEST_BUDGET_EXCEEDED
                    : ExecutionOutcome.Reason.TOKEN_BUDGET_EXCEEDED,
                    outcome.content(), outcome.displayContent(), outcome.acceptance());
        }
        return outcome;
    }
}
