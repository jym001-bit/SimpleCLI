package com.simplecli.core;

/** 触发一次被动上下文恢复的原因；由执行内核分类后交给各模式的 LoopBody 处理。 */
public enum ContextRecoveryTrigger {
    /** 模型请求失败，且错误可确认是上下文超出窗口。 */
    CONTEXT_OVERFLOW,
    /** 模型响应被输出长度上限截断，且协议状态允许安全重试。 */
    TRUNCATED_RESPONSE
}
