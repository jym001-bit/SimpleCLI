package com.simplecli.wechat;

import com.simplecli.policy.AuditLog;
import com.simplecli.tool.ToolOutput;
import com.simplecli.tool.ToolRegistry;

import java.util.concurrent.TimeUnit;

public class WechatToolRegistry extends ToolRegistry {
    private final WechatPolicyDecider decider;

    public WechatToolRegistry(WechatPolicyDecider decider) {
        this.decider = decider;
    }

    /** 微信写入仍由原有 executeToolOutput 策略逐次决策；预判允许时才参与写段。 */
    @Override
    protected boolean isDefinitelyApprovalFree(String name, String argumentsJson) {
        return getClass() == WechatToolRegistry.class
                && (decider == null || decider.decide(name, argumentsJson).allowed());
    }

    @Override
    public ToolOutput executeToolOutput(String name, String argumentsJson) {
        long start = System.nanoTime();
        WechatPolicyDecision decision = decider == null
                ? WechatPolicyDecision.allow()
                : decider.decide(name, argumentsJson);
        if (!decision.allowed()) {
            getAuditLog().record(AuditLog.AuditEntry.denyByPolicy(
                    name,
                    argumentsJson,
                    decision.reason(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)));
            return ToolOutput.failure("微信通道策略拒绝: " + decision.reason());
        }
        return super.doExecuteTool(name, argumentsJson);
    }
}
