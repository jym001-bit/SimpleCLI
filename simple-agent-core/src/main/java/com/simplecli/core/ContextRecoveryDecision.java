package com.simplecli.core;

import java.io.IOException;

/**
 * LoopBody 对一次被动恢复请求的决定。
 *
 * <p>内核只负责“最多一次压缩重试”的循环保护、取消检查和不重复流式输出；
 * 是否启用恢复、如何压缩上下文、如何记录会话与指标，都由应用侧 LoopBody 决定。</p>
 */
public record ContextRecoveryDecision(Action action, IOException failure) {
    public enum Action {
        /** 不处理，按原始失败/截断响应继续原有流程。 */
        NOT_HANDLED,
        /** 应用侧已重建上下文，请内核用同一轮迭代重试模型请求。 */
        RETRY,
        /** 恢复失败，使用携带的异常终止本次执行。 */
        FAILED
    }

    public static ContextRecoveryDecision notHandled() {
        return new ContextRecoveryDecision(Action.NOT_HANDLED, null);
    }

    public static ContextRecoveryDecision retry() {
        return new ContextRecoveryDecision(Action.RETRY, null);
    }

    public static ContextRecoveryDecision failed(IOException failure) {
        return new ContextRecoveryDecision(Action.FAILED, failure);
    }
}
