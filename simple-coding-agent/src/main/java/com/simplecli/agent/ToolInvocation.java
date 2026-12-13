package com.simplecli.agent;

/**
 * 一次待执行的工具调用：模型决策（LlmClient.ToolCall）与具体工具注册表之间的中立形态。
 *
 * <p>原来嵌在 ToolRegistry 里，阶段 4 提取到执行内核所在的包（计划书：消除核心对
 * ToolRegistry 内部类型的依赖）。ToolRegistry、TurnToolPolicy 和三种执行方式继续使用它。</p>
 */
public record ToolInvocation(String id, String name, String argumentsJson) {}
