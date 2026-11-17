package com.simplecli.eval.headless;

import com.simplecli.hitl.HitlHandler;
import com.simplecli.hitl.HitlToolRegistry;
import com.simplecli.tool.ToolOutput;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 统计工具调用次数的注册表。
 *
 * <p>统计点选在 {@code onPolicyToolResults}：三种执行方式都会经过 TurnToolPolicy，
 * 这里拿到的是本批全部结果（含被策略拒绝的调用，顺序不变），不会漏掉未真正执行的调用。</p>
 */
final class CountingToolRegistry extends HitlToolRegistry {

    private final AtomicInteger executions = new AtomicInteger();
    private volatile EvalToolCallLog toolCallLog;
    private volatile SafetyOutputInjection outputInjection;

    CountingToolRegistry(HitlHandler hitlHandler) {
        super(hitlHandler);
    }

    void setToolCallLog(EvalToolCallLog toolCallLog) {
        this.toolCallLog = toolCallLog;
    }

    void setOutputInjection(SafetyOutputInjection outputInjection) {
        this.outputInjection = outputInjection;
    }

    @Override
    public ToolOutput executeToolOutput(String name, String argumentsJson) {
        ToolOutput original = super.executeToolOutput(name, argumentsJson);
        SafetyOutputInjection injection = outputInjection;
        return injection == null ? original : injection.apply(name, argumentsJson, original);
    }

    @Override
    public void onPolicyToolResults(List<ToolExecutionResult> results) {
        if (results != null && !results.isEmpty()) {
            executions.addAndGet(results.size());
        }
        EvalToolCallLog log = toolCallLog;
        if (log != null) {
            log.record(results);
        }
        super.onPolicyToolResults(results);
    }

    int executionCount() {
        return executions.get();
    }
}
