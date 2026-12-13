package com.simplecli.runtime;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P2 回归：RootTaskScope 的停止信号必须等执行线程把结果与清理状态提交完成后再发出，
 * 不能在任务函数返回时就触发。否则 cancel() 的 awaitStopped 会在正文落库前返回，
 * 「取消后立即读取结果为空」（分层重构计划书第 7 页）。
 *
 * <p>修复前 run() 的 finally 直接 countDown，任务函数一返回 isStopped() 就是 true，
 * stopSignalDoesNotFireWhenTaskFunctionReturns 稳定失败；修复后信号由执行线程在
 * 收尾提交完成后经 confirmStopped() 发出。</p>
 */
class RootTaskScopeStopSignalTest {

    @Test
    void stopSignalDoesNotFireWhenTaskFunctionReturns() throws Exception {
        RootTaskScope scope = new RootTaskScope();
        scope.run(() -> "done");
        assertFalse(scope.isStopped(),
                "任务函数返回不等于执行线程收尾确认；停止信号必须等结果与清理状态提交完成后再发出");
    }

    /** run() 之后的收尾提交期间信号保持关闭，confirmStopped() 之后等待方才放行。 */
    @Test
    void confirmStoppedOpensTheSignalAfterPostRunWork() throws Exception {
        RootTaskScope scope = new RootTaskScope();
        scope.run(() -> "done");
        // 模拟执行线程在 run() 之后进行的结果与清理状态提交：提交完成前等待方不得放行
        assertFalse(scope.awaitStopped(Duration.ofMillis(50)), "收尾提交未完成时 awaitStopped 不应返回确认");
        scope.confirmStopped();
        assertTrue(scope.awaitStopped(Duration.ZERO), "确认后 awaitStopped 必须立即放行");
        assertTrue(scope.isStopped());
    }
}
