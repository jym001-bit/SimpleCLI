package com.simplecli.runtime;

import com.simplecli.agent.Agent;
import com.simplecli.agent.AgentOrchestrator;
import com.simplecli.agent.PlanExecuteAgent;
import com.simplecli.llm.LlmClient;

import java.io.PrintStream;
import java.util.Objects;

/**
 * Plan 与 Team 模式共用的会话级装配：工具注册表、记忆管理器和会话记录都取自当前
 * ReAct 会话，模型客户端、审阅回调和输出流由各入口自己传入。
 *
 * <p>审阅回调是入口策略，不是这里的默认值：交互式 CLI 传入人工审阅
 * （Enter 执行 / Ctrl+O 展开 / ESC 取消 / I 补充）；全屏 TUI 目前传入自动执行回调，
 * 界面只显示逐轮汇总——这是两个入口的既有差异，改动任一侧都在各自入口调整。</p>
 */
public final class ModeAgents {
    private ModeAgents() {
    }

    /** 计划模式装配：依赖来自当前 ReAct 会话，审阅回调与输出流由入口决定。 */
    public static PlanExecuteAgent planAgent(LlmClient llmClient,
                                             Agent reactAgent,
                                             PlanExecuteAgent.PlanReviewHandler reviewHandler,
                                             PrintStream out) {
        Objects.requireNonNull(llmClient, "llmClient");
        Objects.requireNonNull(reactAgent, "reactAgent");
        PlanExecuteAgent planAgent = new PlanExecuteAgent(
                llmClient,
                reactAgent.getToolRegistry(),
                reactAgent.getMemoryManager(),
                reviewHandler,
                out);
        planAgent.setConversationLedger(reactAgent.getConversationLedger());
        return planAgent;
    }

    /** 团队模式装配：与计划模式共用同一批会话资源，输出流由入口决定。 */
    public static AgentOrchestrator teamAgent(LlmClient llmClient, Agent reactAgent, PrintStream out) {
        Objects.requireNonNull(llmClient, "llmClient");
        Objects.requireNonNull(reactAgent, "reactAgent");
        AgentOrchestrator orchestrator = new AgentOrchestrator(
                llmClient,
                reactAgent.getToolRegistry(),
                reactAgent.getMemoryManager(),
                out);
        orchestrator.setConversationLedger(reactAgent.getConversationLedger());
        return orchestrator;
    }
}
